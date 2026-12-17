// aurender-audio: Aurender's sound capture on Windows. Started by the mod (WindowsSound.java), the way pw-record is
// on Linux. It writes ONE continuous raw stream to stdout: 48 kHz, 8 channels, signed 16 bit little endian
// (4 stereo tracks: 0 Minecraft, 1 other programs, 2 mic, 3 unused/silent), at real-time pace, silence where
// nothing plays. The mod stamps what it reads with its own clock.
//
// Per-program capture uses the Windows "process loopback" API (the one OBS's Application Audio Capture uses):
// Windows 10 build 19041 (2004) or newer. It hears only that program (and its child processes), nothing else.
//
// Usage: aurender-audio --minecraft <pid> [--program <exe name>]... [--mic] [--delay <ms>]
//   --minecraft <pid>  the game's process id (the track 0 source)
//   --program <exe>    a program by exe name (e.g. Discord.exe); several allowed, all go to track 1
//   --mic              the default microphone, track 2
//   --delay <ms>       how far behind real time the stream runs, so late packets still land (default 60)
// Ends when its stdin closes or the output is closed. Diagnostics go to stderr; "problem: ..." lines are for chat.

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <tlhelp32.h>
#include <fcntl.h>
#include <io.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <string>
#include <vector>
#include <mutex>
#include <thread>
#include <atomic>
#include <algorithm>
#include <cstdarg>

static const int RATE = 48000;
static const int TRACKS = 4;
static const long long RING = 48000LL * 4; // frames kept per source
static const DWORD AF_AUTOCONVERT = 0x80000000, AF_SRC_DEFAULT = 0x08000000;

static LARGE_INTEGER g_freq;
static long long g_t0;            // QPC ticks at start
static std::mutex g_mx;           // guards the rings and outPos
static long long g_outPos = 0;    // frames already written
static std::atomic<bool> g_quit(false);
static int g_delayMs = 60;

static long long qpc() { LARGE_INTEGER c; QueryPerformanceCounter(&c); return c.QuadPart; }
static double secs(long long ticks) { return (double)ticks / (double)g_freq.QuadPart; }

static std::mutex g_logMx;
static void logf(const char* fmt, ...) {
    std::lock_guard<std::mutex> l(g_logMx);
    va_list a; va_start(a, fmt);
    vfprintf(stderr, fmt, a);
    va_end(a);
    fputc('\n', stderr);
    fflush(stderr);
}

enum Kind { PROCESS_ID, PROCESS_NAME, MIC };

struct Source {
    Kind kind;
    int track;
    DWORD pid = 0;          // PROCESS_ID
    std::wstring name;      // PROCESS_NAME (exe)
    std::string label;
    bool important = false; // a failure is told to the player
    std::vector<float> ring; // RING frames, stereo float
    long long nextIdx = -1;
};

// ---- process loopback parameters (not in every SDK / mingw header) ----------------------------------------------
struct LoopbackParams { DWORD TargetProcessId; int Mode; }; // Mode 0 = include the process tree
struct ActivationParams { int Type; LoopbackParams Loopback; }; // Type 1 = process loopback
static const GUID IID_Agile = { 0x94ea2b94, 0xe9cc, 0x49e0, { 0xc0, 0xff, 0xee, 0x64, 0xca, 0x8f, 0x5b, 0x90 } };

class Handler : public IActivateAudioInterfaceCompletionHandler {
    LONG ref = 1;
public:
    HANDLE ev;
    IAudioClient* client = nullptr;
    HRESULT hr = E_FAIL;
    Handler() { ev = CreateEventW(nullptr, FALSE, FALSE, nullptr); }
    virtual ~Handler() { CloseHandle(ev); }
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (riid == IID_IUnknown || riid == __uuidof(IActivateAudioInterfaceCompletionHandler) || riid == IID_Agile) {
            *ppv = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return InterlockedIncrement(&ref); }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG r = InterlockedDecrement(&ref);
        if (r == 0) delete this;
        return r;
    }
    STDMETHODIMP ActivateCompleted(IActivateAudioInterfaceAsyncOperation* op) override {
        HRESULT act = E_FAIL;
        IUnknown* unk = nullptr;
        HRESULT h = op->GetActivateResult(&act, &unk);
        if (SUCCEEDED(h) && SUCCEEDED(act) && unk) {
            unk->QueryInterface(__uuidof(IAudioClient), (void**)&client);
        }
        hr = FAILED(h) ? h : act;
        if (unk) unk->Release();
        SetEvent(ev);
        return S_OK;
    }
};

struct Fmt { WORD tag; WORD bits; int rate; DWORD flags; REFERENCE_TIME dur; };

static IAudioClient* activateProcess(DWORD pid, HRESULT* why) {
    ActivationParams ap = {};
    ap.Type = 1;
    ap.Loopback.TargetProcessId = pid;
    ap.Loopback.Mode = 0;
    PROPVARIANT pv = {};
    pv.vt = VT_BLOB;
    pv.blob.cbSize = sizeof(ap);
    pv.blob.pBlobData = (BYTE*)&ap;
    Handler* h = new Handler();
    IActivateAudioInterfaceAsyncOperation* op = nullptr;
    HRESULT hr = ActivateAudioInterfaceAsync(L"VAD\\Process_Loopback", __uuidof(IAudioClient), &pv, h, &op);
    IAudioClient* c = nullptr;
    if (SUCCEEDED(hr)) {
        WaitForSingleObject(h->ev, 5000);
        hr = h->hr;
        c = h->client;
        h->client = nullptr;
    }
    if (op) op->Release();
    h->Release();
    *why = hr;
    return c;
}

static IAudioClient* activateMic(HRESULT* why) {
    IMMDeviceEnumerator* en = nullptr;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en);
    IMMDevice* dev = nullptr;
    IAudioClient* c = nullptr;
    if (SUCCEEDED(hr)) hr = en->GetDefaultAudioEndpoint(eCapture, eConsole, &dev);
    if (SUCCEEDED(hr)) hr = dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&c);
    if (dev) dev->Release();
    if (en) en->Release();
    *why = hr;
    return c;
}

struct Open {
    IAudioClient* client = nullptr;
    IAudioCaptureClient* cap = nullptr;
    HANDLE ev = nullptr;
    Fmt fmt = {};
    void close() {
        if (client) client->Stop();
        if (cap) cap->Release();
        if (client) client->Release();
        if (ev) CloseHandle(ev);
        client = nullptr; cap = nullptr; ev = nullptr;
    }
};

// Opens and starts the capture of a source. Formats are tried until one is accepted.
static bool openSource(Source& s, DWORD pid, Open& o, HRESULT* lastHr) {
    static const Fmt tries[] = {
        { WAVE_FORMAT_IEEE_FLOAT, 32, 48000, AF_AUTOCONVERT | AF_SRC_DEFAULT, 0 },
        { WAVE_FORMAT_PCM, 16, 44100, 0, 200000 }, // what Microsoft's process loopback sample asks for
        { WAVE_FORMAT_IEEE_FLOAT, 32, 48000, 0, 0 },
        { WAVE_FORMAT_PCM, 16, 48000, AF_AUTOCONVERT | AF_SRC_DEFAULT, 0 },
        { WAVE_FORMAT_PCM, 16, 44100, AF_AUTOCONVERT | AF_SRC_DEFAULT, 200000 },
    };
    for (const Fmt& f : tries) {
        HRESULT hr = S_OK;
        IAudioClient* c = s.kind == MIC ? activateMic(&hr) : activateProcess(pid, &hr);
        if (!c) { *lastHr = hr; if (s.kind == MIC) return false; continue; }
        WAVEFORMATEX w = {};
        w.wFormatTag = f.tag;
        w.nChannels = 2;
        w.nSamplesPerSec = f.rate;
        w.wBitsPerSample = f.bits;
        w.nBlockAlign = 2 * f.bits / 8;
        w.nAvgBytesPerSec = w.nBlockAlign * f.rate;
        DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK | f.flags;
        if (s.kind != MIC) flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
        hr = c->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, f.dur, 0, &w, nullptr);
        IAudioCaptureClient* cap = nullptr;
        HANDLE ev = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (SUCCEEDED(hr)) hr = c->SetEventHandle(ev);
        if (SUCCEEDED(hr)) hr = c->GetService(__uuidof(IAudioCaptureClient), (void**)&cap);
        if (SUCCEEDED(hr)) hr = c->Start();
        if (FAILED(hr)) {
            *lastHr = hr;
            if (cap) cap->Release();
            c->Release();
            CloseHandle(ev);
            continue;
        }
        o.client = c; o.cap = cap; o.ev = ev; o.fmt = f;
        return true;
    }
    return false;
}

// ---- finding a program by exe name: the root of its processes (one whose parent isn't the same program) -----------
static DWORD findProgram(const std::wstring& name) {
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) return 0;
    std::vector<PROCESSENTRY32W> match;
    PROCESSENTRY32W e; e.dwSize = sizeof(e);
    if (Process32FirstW(snap, &e)) {
        do {
            if (_wcsicmp(e.szExeFile, name.c_str()) == 0) match.push_back(e);
        } while (Process32NextW(snap, &e));
    }
    CloseHandle(snap);
    for (auto& m : match) {
        bool parentIsSame = false;
        for (auto& o : match) if (o.th32ProcessID == m.th32ParentProcessID) parentIsSame = true;
        if (!parentIsSame) return m.th32ProcessID;
    }
    return 0;
}

static bool processAlive(DWORD pid) {
    HANDLE h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!h) return false;
    DWORD code = 0;
    bool alive = GetExitCodeProcess(h, &code) && code == STILL_ACTIVE;
    CloseHandle(h);
    return alive;
}

// ---- putting packets on the timeline -------------------------------------------------------------------------------
static void putFrames(Source& s, const std::vector<float>& st, long long idx) {
    long long n = (long long)(st.size() / 2);
    std::lock_guard<std::mutex> l(g_mx);
    if (idx < g_outPos) { // too late: what has gone out is gone, keep the rest
        long long cut = g_outPos - idx;
        if (cut >= n) return;
        idx += cut; n -= cut;
        for (long long i = 0; i < n; i++) {
            long long p = (idx + i) % RING;
            s.ring[p * 2] += st[(cut + i) * 2];
            s.ring[p * 2 + 1] += st[(cut + i) * 2 + 1];
        }
        return;
    }
    if (idx + n > g_outPos + RING) n = std::max(0LL, g_outPos + RING - idx);
    for (long long i = 0; i < n; i++) {
        long long p = (idx + i) % RING;
        s.ring[p * 2] += st[i * 2];
        s.ring[p * 2 + 1] += st[i * 2 + 1];
    }
}

static void drain(Source& s, Open& o) {
    UINT32 pkt = 0;
    while (!g_quit && SUCCEEDED(o.cap->GetNextPacketSize(&pkt)) && pkt > 0) {
        BYTE* data = nullptr;
        UINT32 n = 0;
        DWORD fl = 0;
        UINT64 pos = 0;
        if (FAILED(o.cap->GetBuffer(&data, &n, &fl, nullptr, &pos))) return;
        std::vector<float> st((size_t)n * 2, 0.0f);
        if (!(fl & AUDCLNT_BUFFERFLAGS_SILENT)) {
            if (o.fmt.tag == WAVE_FORMAT_IEEE_FLOAT) {
                memcpy(st.data(), data, (size_t)n * 2 * sizeof(float));
            } else {
                const short* p = (const short*)data;
                for (size_t i = 0; i < (size_t)n * 2; i++) st[i] = p[i] / 32768.0f;
            }
        }
        o.cap->ReleaseBuffer(n);
        if (o.fmt.rate != RATE && n > 0) { // linear resample to 48 kHz
            size_t outN = (size_t)((double)n * RATE / o.fmt.rate + 0.5);
            std::vector<float> rs(outN * 2);
            for (size_t i = 0; i < outN; i++) {
                double src = (double)i * o.fmt.rate / RATE;
                size_t a = (size_t)src;
                size_t b = std::min(a + 1, (size_t)n - 1);
                float t = (float)(src - a);
                for (int c = 0; c < 2; c++) rs[i * 2 + c] = st[a * 2 + c] * (1 - t) + st[b * 2 + c] * t;
            }
            st.swap(rs);
        }
        // where the packet's first frame sits: by its own time stamp, else now
        long long nowT = qpc();
        long long ts = nowT;
        if (!(fl & AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR) && pos != 0) {
            long long t = (long long)((double)pos * 1e-7 * (double)g_freq.QuadPart);
            if (std::llabs(t - nowT) < g_freq.QuadPart) ts = t; // within a second of now, else not trusted
        }
        long long idx = (long long)std::llround(secs(ts - g_t0) * RATE);
        if (s.nextIdx >= 0 && std::llabs(idx - s.nextIdx) <= RATE * 30 / 1000) idx = s.nextIdx; // a run without a break
        s.nextIdx = idx + (long long)(st.size() / 2);
        putFrames(s, st, idx);
    }
}

static void sourceThread(Source* s) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    int failures = 0;
    while (!g_quit) {
        DWORD pid = s->pid;
        if (s->kind == PROCESS_NAME) pid = findProgram(s->name);
        if (s->kind != MIC && pid == 0) { // not running (yet)
            for (int i = 0; i < 20 && !g_quit; i++) Sleep(100);
            continue;
        }
        Open o;
        HRESULT hr = S_OK;
        if (!openSource(*s, pid, o, &hr)) {
            failures++;
            logf("%s: could not start capture (0x%08lx), try %d", s->label.c_str(), (unsigned long)hr, failures);
            if (failures == 3 && s->important) {
                logf("problem: the game's sound can't be captured (0x%08lx). This needs Windows 10 version 2004 or newer", (unsigned long)hr);
            }
            for (int i = 0; i < 30 && !g_quit; i++) Sleep(100);
            continue;
        }
        failures = 0;
        s->nextIdx = -1;
        logf("%s: capturing%s%lu (%d Hz, %s)", s->label.c_str(), s->kind == MIC ? "" : " pid ", s->kind == MIC ? 0UL : (unsigned long)pid,
             o.fmt.rate, o.fmt.tag == WAVE_FORMAT_IEEE_FLOAT ? "float" : "16 bit");
        long long lastCheck = qpc();
        while (!g_quit) {
            DWORD w = WaitForSingleObject(o.ev, 20);
            if (w == WAIT_OBJECT_0 || w == WAIT_TIMEOUT) drain(*s, o);
            if (secs(qpc() - lastCheck) > 2.0) {
                lastCheck = qpc();
                if (s->kind == PROCESS_ID && !processAlive(s->pid)) break;
                if (s->kind == PROCESS_NAME && findProgram(s->name) != pid) break; // gone or restarted: start again
            }
        }
        o.close();
    }
    CoUninitialize();
}

// ---- the output ----------------------------------------------------------------------------------------------------
static void outputLoop(std::vector<Source*>& sources) {
    const int CHUNK = 480; // 10 ms
    std::vector<short> out((size_t)CHUNK * TRACKS * 2);
    while (!g_quit) {
        long long target = (long long)(secs(qpc() - g_t0) * RATE) - (long long)g_delayMs * RATE / 1000;
        bool wrote = false;
        while (!g_quit && g_outPos + CHUNK <= target) {
            std::fill(out.begin(), out.end(), (short)0);
            {
                std::lock_guard<std::mutex> l(g_mx);
                for (Source* s : sources) {
                    for (int i = 0; i < CHUNK; i++) {
                        long long p = (g_outPos + i) % RING;
                        for (int c = 0; c < 2; c++) {
                            float v = s->ring[p * 2 + c];
                            s->ring[p * 2 + c] = 0.0f;
                            int cur = out[(size_t)i * TRACKS * 2 + s->track * 2 + c] + (int)std::lround(std::max(-1.0f, std::min(1.0f, v)) * 32767.0f);
                            out[(size_t)i * TRACKS * 2 + s->track * 2 + c] = (short)std::max(-32768, std::min(32767, cur));
                        }
                    }
                }
                g_outPos += CHUNK;
            }
            if (fwrite(out.data(), sizeof(short), out.size(), stdout) != out.size()) { g_quit = true; return; }
            wrote = true;
        }
        if (wrote) fflush(stdout);
        Sleep(2);
    }
}

static void stdinWatch() {
    HANDLE in = GetStdHandle(STD_INPUT_HANDLE);
    char b[64];
    DWORD n;
    while (ReadFile(in, b, sizeof(b), &n, nullptr) && n > 0) {
    }
    g_quit = true; // the mod closed it, or is gone
}

static std::wstring widen(const char* s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, nullptr, 0);
    std::wstring w((size_t)std::max(n, 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s, -1, &w[0], n);
    w.resize(n > 0 ? n - 1 : 0);
    return w;
}

int main(int argc, char** argv) {
    _setmode(_fileno(stdout), _O_BINARY);
    setvbuf(stdout, nullptr, _IOFBF, 1 << 16);
    QueryPerformanceFrequency(&g_freq);
    std::vector<Source*> sources;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        if (a == "--minecraft" && i + 1 < argc) {
            Source* s = new Source();
            s->kind = PROCESS_ID; s->track = 0; s->pid = (DWORD)strtoul(argv[++i], nullptr, 10);
            s->label = "minecraft"; s->important = true;
            sources.push_back(s);
        } else if (a == "--program" && i + 1 < argc) {
            Source* s = new Source();
            s->kind = PROCESS_NAME; s->track = 1; s->name = widen(argv[++i]);
            s->label = std::string("program ") + argv[i];
            sources.push_back(s);
        } else if (a == "--mic") {
            Source* s = new Source();
            s->kind = MIC; s->track = 2; s->label = "mic";
            sources.push_back(s);
        } else if (a == "--delay" && i + 1 < argc) {
            g_delayMs = std::max(20, std::min(500, atoi(argv[++i])));
        }
    }
    for (Source* s : sources) s->ring.assign((size_t)RING * 2, 0.0f);
    g_t0 = qpc();
    std::thread(stdinWatch).detach();
    std::vector<std::thread> threads;
    for (Source* s : sources) threads.emplace_back(sourceThread, s);
    logf("started: %d sources, delay %d ms", (int)sources.size(), g_delayMs);
    outputLoop(sources);
    g_quit = true;
    for (auto& t : threads) t.join();
    return 0;
}
