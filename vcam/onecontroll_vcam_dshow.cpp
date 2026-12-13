// OneControll DirectShow Virtual Camera Source Filter (Windows 10 & 11 compatible)
// Self-contained COM DLL (no DirectShow BaseClasses dependency).
// Reads live 1280x720 double-buffered NV12 frames from C:\ProgramData\OneControll\cam_shm.bin
// and serves them as a standard DirectShow Video Capture Source ("OneControll Camera")
// supporting both MEDIASUBTYPE_NV12 and MEDIASUBTYPE_RGB24 for Discord, Zoom, Chrome, OBS, etc.

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <dshow.h>
#include <ks.h>
#include <ksmedia.h>
#include <dvdmedia.h>
#include <olectl.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <algorithm>

#pragma comment(lib, "strmiids.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "oleaut32.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "winmm.lib")

// {8F5B02C3-6D4E-4A29-8B73-2E9F4C6A8B32}
static const GUID CLSID_OneControllDShowCam = {
    0x8f5b02c3, 0x6d4e, 0x4a29, { 0x8b, 0x73, 0x2e, 0x9f, 0x4c, 0x6a, 0x8b, 0x32 }
};
static const wchar_t* VCAM_CLSID_STR = L"{8F5B02C3-6D4E-4A29-8B73-2E9F4C6A8B32}";
static const wchar_t* VCAM_FRIENDLY_NAME = L"OneControll Camera";
static const wchar_t* SHM_FILE_PATH = L"C:\\ProgramData\\OneControll\\cam_shm.bin";

static constexpr int CAM_W = 1280;
static constexpr int CAM_H = 720;
static constexpr int NV12_SIZE = CAM_W * CAM_H * 3 / 2;
static constexpr int RGB24_SIZE = CAM_W * CAM_H * 3;
static constexpr int SHM_HEADER_SIZE = 20; // seq(4) + w(4) + h(4) + active(4) + front_idx(4)
static constexpr int SHM_TOTAL_SIZE = SHM_HEADER_SIZE + NV12_SIZE * 2;
static constexpr REFERENCE_TIME FRAME_DURATION_30FPS = 333333; // 30 fps in 100ns units

static HMODULE g_hModule = nullptr;
static std::atomic<long> g_dllRefCount{ 0 };

// ----------------------------------------------------------------------------
// Shared Memory Reader (matches src/vcam.rs exact double-buffered layout)
// ----------------------------------------------------------------------------
struct ShmReader {
    HANDLE hFile = INVALID_HANDLE_VALUE;
    HANDLE hMap = nullptr;
    const uint8_t* ptr = nullptr;

    void EnsureOpen() {
        if (ptr) return;
        hFile = CreateFileW(
            SHM_FILE_PATH,
            GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            nullptr,
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL,
            nullptr);
        if (hFile == INVALID_HANDLE_VALUE) return;
        hMap = CreateFileMappingW(hFile, nullptr, PAGE_READONLY, 0, SHM_TOTAL_SIZE, nullptr);
        if (!hMap) {
            CloseHandle(hFile);
            hFile = INVALID_HANDLE_VALUE;
            return;
        }
        ptr = static_cast<const uint8_t*>(MapViewOfFile(hMap, FILE_MAP_READ, 0, 0, SHM_TOTAL_SIZE));
        if (!ptr) {
            CloseHandle(hMap);
            CloseHandle(hFile);
            hMap = nullptr;
            hFile = INVALID_HANDLE_VALUE;
        }
    }

    void Close() {
        if (ptr) { UnmapViewOfFile(ptr); ptr = nullptr; }
        if (hMap) { CloseHandle(hMap); hMap = nullptr; }
        if (hFile != INVALID_HANDLE_VALUE) { CloseHandle(hFile); hFile = INVALID_HANDLE_VALUE; }
    }

    ~ShmReader() { Close(); }

    bool ReadNv12(uint8_t* dst, int32_t& outSeq) {
        EnsureOpen();
        if (!ptr) return false;
        const auto* hdr = reinterpret_cast<const volatile int32_t*>(ptr);
        int32_t active = hdr[3];
        if (!active) return false;
        int32_t seq = hdr[0];
        int32_t frontIdx = hdr[4] & 1;
        const uint8_t* src = ptr + SHM_HEADER_SIZE + (frontIdx * NV12_SIZE);
        std::memcpy(dst, src, NV12_SIZE);
        outSeq = seq;
        return true;
    }
};

static inline uint8_t ClampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Convert NV12 (top-down) -> bottom-up BGR24 (DirectShow RGB24)
static void ConvertNv12ToBgr24BottomUp(const uint8_t* nv12, uint8_t* bgr) {
    const uint8_t* yPlane = nv12;
    const uint8_t* uvPlane = nv12 + (CAM_W * CAM_H);
    for (int y = 0; y < CAM_H; ++y) {
        const uint8_t* yRow = yPlane + y * CAM_W;
        const uint8_t* uvRow = uvPlane + (y >> 1) * CAM_W;
        uint8_t* dstRow = bgr + (CAM_H - 1 - y) * (CAM_W * 3);
        for (int x = 0; x < CAM_W; ++x) {
            int Y = static_cast<int>(yRow[x]) - 16;
            if (Y < 0) Y = 0;
            int U = static_cast<int>(uvRow[(x & ~1)]) - 128;
            int V = static_cast<int>(uvRow[(x & ~1) + 1]) - 128;
            int c = 298 * Y;
            int r = (c + 409 * V + 128) >> 8;
            int g = (c - 100 * U - 208 * V + 128) >> 8;
            int b = (c + 516 * U + 128) >> 8;
            dstRow[x * 3 + 0] = ClampU8(b);
            dstRow[x * 3 + 1] = ClampU8(g);
            dstRow[x * 3 + 2] = ClampU8(r);
        }
    }
}

static void FillStandbyNv12(uint8_t* nv12) {
    // Deep slate standby frame (Y=24, UV=128)
    std::memset(nv12, 24, CAM_W * CAM_H);
    std::memset(nv12 + CAM_W * CAM_H, 128, CAM_W * CAM_H / 2);
}

static void FillStandbyBgr24(uint8_t* bgr) {
    for (int i = 0; i < CAM_W * CAM_H; ++i) {
        bgr[i * 3 + 0] = 28;
        bgr[i * 3 + 1] = 22;
        bgr[i * 3 + 2] = 18;
    }
}

// ----------------------------------------------------------------------------
// MediaType helpers (index 0 = NV12, index 1 = RGB24)
// ----------------------------------------------------------------------------
static bool BuildMediaType(int index, AM_MEDIA_TYPE* pmt) {
    if (!pmt || (index != 0 && index != 1)) return false;
    std::memset(pmt, 0, sizeof(AM_MEDIA_TYPE));
    auto* vih = static_cast<VIDEOINFOHEADER*>(CoTaskMemAlloc(sizeof(VIDEOINFOHEADER)));
    if (!vih) return false;
    std::memset(vih, 0, sizeof(VIDEOINFOHEADER));

    vih->rcSource = { 0, 0, CAM_W, CAM_H };
    vih->rcTarget = { 0, 0, CAM_W, CAM_H };
    vih->AvgTimePerFrame = FRAME_DURATION_30FPS;
    vih->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    vih->bmiHeader.biWidth = CAM_W;
    vih->bmiHeader.biHeight = CAM_H;
    vih->bmiHeader.biPlanes = 1;

    pmt->majortype = MEDIATYPE_Video;
    pmt->bFixedSizeSamples = TRUE;
    pmt->bTemporalCompression = FALSE;
    pmt->formattype = FORMAT_VideoInfo;
    pmt->cbFormat = sizeof(VIDEOINFOHEADER);
    pmt->pbFormat = reinterpret_cast<BYTE*>(vih);

    if (index == 0) {
        pmt->subtype = MEDIASUBTYPE_NV12;
        pmt->lSampleSize = NV12_SIZE;
        vih->bmiHeader.biBitCount = 12;
        vih->bmiHeader.biCompression = MAKEFOURCC('N', 'V', '1', '2');
        vih->bmiHeader.biSizeImage = NV12_SIZE;
        vih->dwBitRate = static_cast<DWORD>(NV12_SIZE * 8ULL * 30ULL);
    } else {
        pmt->subtype = MEDIASUBTYPE_RGB24;
        pmt->lSampleSize = RGB24_SIZE;
        vih->bmiHeader.biBitCount = 24;
        vih->bmiHeader.biCompression = BI_RGB;
        vih->bmiHeader.biSizeImage = RGB24_SIZE;
        vih->dwBitRate = static_cast<DWORD>(RGB24_SIZE * 8ULL * 30ULL);
    }
    return true;
}

static void FreeMediaTypeData(AM_MEDIA_TYPE& mt) {
    if (mt.cbFormat && mt.pbFormat) {
        CoTaskMemFree(mt.pbFormat);
        mt.pbFormat = nullptr;
        mt.cbFormat = 0;
    }
    if (mt.pUnk) {
        mt.pUnk->Release();
        mt.pUnk = nullptr;
    }
}

static HRESULT CopyMediaType(AM_MEDIA_TYPE* dst, const AM_MEDIA_TYPE* src) {
    if (!dst || !src) return E_POINTER;
    *dst = *src;
    dst->pbFormat = nullptr;
    dst->pUnk = nullptr;
    if (src->cbFormat && src->pbFormat) {
        dst->pbFormat = static_cast<BYTE*>(CoTaskMemAlloc(src->cbFormat));
        if (!dst->pbFormat) return E_OUTOFMEMORY;
        std::memcpy(dst->pbFormat, src->pbFormat, src->cbFormat);
    }
    if (src->pUnk) {
        dst->pUnk = src->pUnk;
        dst->pUnk->AddRef();
    }
    return S_OK;
}

// ----------------------------------------------------------------------------
// Forward declarations
// ----------------------------------------------------------------------------
class OneControllFilter;
class OneControllPin;

// ----------------------------------------------------------------------------
// IEnumMediaTypes
// ----------------------------------------------------------------------------
class EnumMediaTypesImpl final : public IEnumMediaTypes {
    std::atomic<long> m_ref{ 1 };
    int m_pos = 0;
public:
    EnumMediaTypesImpl(int pos = 0) : m_pos(pos) { ++g_dllRefCount; }
    ~EnumMediaTypesImpl() { --g_dllRefCount; }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumMediaTypes) {
            *ppv = static_cast<IEnumMediaTypes*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++m_ref; }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --m_ref;
        if (r == 0) delete this;
        return r;
    }
    HRESULT STDMETHODCALLTYPE Next(ULONG cMediaTypes, AM_MEDIA_TYPE** ppMediaTypes, ULONG* pcFetched) override {
        if (!ppMediaTypes) return E_POINTER;
        ULONG fetched = 0;
        while (fetched < cMediaTypes && m_pos < 2) {
            auto* mt = static_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
            if (!mt) break;
            if (!BuildMediaType(m_pos, mt)) {
                CoTaskMemFree(mt);
                break;
            }
            ppMediaTypes[fetched++] = mt;
            ++m_pos;
        }
        if (pcFetched) *pcFetched = fetched;
        return fetched == cMediaTypes ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG cMediaTypes) override {
        m_pos = (std::min)(2, m_pos + static_cast<int>(cMediaTypes));
        return m_pos < 2 ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Reset() override { m_pos = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE Clone(IEnumMediaTypes** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new EnumMediaTypesImpl(m_pos);
        return S_OK;
    }
};

// ----------------------------------------------------------------------------
// IEnumPins
// ----------------------------------------------------------------------------
class EnumPinsImpl final : public IEnumPins {
    std::atomic<long> m_ref{ 1 };
    IPin* m_pin = nullptr;
    int m_pos = 0;
public:
    EnumPinsImpl(IPin* pin, int pos = 0) : m_pin(pin), m_pos(pos) {
        ++g_dllRefCount;
        if (m_pin) m_pin->AddRef();
    }
    ~EnumPinsImpl() {
        if (m_pin) m_pin->Release();
        --g_dllRefCount;
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IEnumPins) {
            *ppv = static_cast<IEnumPins*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++m_ref; }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --m_ref;
        if (r == 0) delete this;
        return r;
    }
    HRESULT STDMETHODCALLTYPE Next(ULONG cPins, IPin** ppPins, ULONG* pcFetched) override {
        if (!ppPins) return E_POINTER;
        ULONG fetched = 0;
        if (cPins > 0 && m_pos == 0 && m_pin) {
            ppPins[0] = m_pin;
            m_pin->AddRef();
            m_pos = 1;
            fetched = 1;
        }
        if (pcFetched) *pcFetched = fetched;
        return fetched == cPins ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Skip(ULONG cPins) override {
        if (cPins > 0) m_pos = 1;
        return m_pos == 0 ? S_OK : S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE Reset() override { m_pos = 0; return S_OK; }
    HRESULT STDMETHODCALLTYPE Clone(IEnumPins** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new EnumPinsImpl(m_pin, m_pos);
        return S_OK;
    }
};

// ----------------------------------------------------------------------------
// Output Capture Pin (IPin + IAMStreamConfig + IKsPropertySet)
// ----------------------------------------------------------------------------
class OneControllPin final : public IPin, public IAMStreamConfig, public IKsPropertySet {
    std::atomic<long> m_ref{ 1 };
    OneControllFilter* m_filter = nullptr;
    CRITICAL_SECTION m_cs;
    IPin* m_connected = nullptr;
    IMemInputPin* m_memInput = nullptr;
    IMemAllocator* m_allocator = nullptr;
    AM_MEDIA_TYPE m_mt{};
    bool m_isNv12 = true;

    HANDLE m_thread = nullptr;
    std::atomic<bool> m_stop{ false };
    std::atomic<bool> m_paused{ false };

public:
    explicit OneControllPin(OneControllFilter* filter);
    ~OneControllPin();

    void StartStreaming();
    void PauseStreaming();
    void StopStreaming();

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override;
    ULONG STDMETHODCALLTYPE AddRef() override { return ++m_ref; }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --m_ref;
        if (r == 0) delete this;
        return r;
    }

    // IPin
    HRESULT STDMETHODCALLTYPE Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) override;
    HRESULT STDMETHODCALLTYPE ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) override { return E_UNEXPECTED; }
    HRESULT STDMETHODCALLTYPE Disconnect() override;
    HRESULT STDMETHODCALLTYPE ConnectedTo(IPin** pPin) override;
    HRESULT STDMETHODCALLTYPE ConnectionMediaType(AM_MEDIA_TYPE* pmt) override;
    HRESULT STDMETHODCALLTYPE QueryPinInfo(PIN_INFO* pInfo) override;
    HRESULT STDMETHODCALLTYPE QueryDirection(PIN_DIRECTION* pPinDir) override {
        if (!pPinDir) return E_POINTER;
        *pPinDir = PINDIR_OUTPUT;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QueryId(LPWSTR* Id) override {
        if (!Id) return E_POINTER;
        const wchar_t* id = L"Capture";
        *Id = static_cast<LPWSTR>(CoTaskMemAlloc((wcslen(id) + 1) * sizeof(wchar_t)));
        if (!*Id) return E_OUTOFMEMORY;
        wcscpy_s(*Id, wcslen(id) + 1, id);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QueryAccept(const AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        if (pmt->majortype == MEDIATYPE_Video &&
            (pmt->subtype == MEDIASUBTYPE_NV12 || pmt->subtype == MEDIASUBTYPE_RGB24)) {
            return S_OK;
        }
        return S_FALSE;
    }
    HRESULT STDMETHODCALLTYPE EnumMediaTypes(IEnumMediaTypes** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new EnumMediaTypesImpl(0);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QueryInternalConnections(IPin**, ULONG*) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE EndOfStream() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE BeginFlush() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE EndFlush() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) override { return S_OK; }

    // IAMStreamConfig
    HRESULT STDMETHODCALLTYPE SetFormat(AM_MEDIA_TYPE* pmt) override {
        if (!pmt) return E_POINTER;
        if (QueryAccept(pmt) != S_OK) return VFW_E_TYPE_NOT_ACCEPTED;
        EnterCriticalSection(&m_cs);
        FreeMediaTypeData(m_mt);
        CopyMediaType(&m_mt, pmt);
        m_isNv12 = (m_mt.subtype == MEDIASUBTYPE_NV12);
        LeaveCriticalSection(&m_cs);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetFormat(AM_MEDIA_TYPE** ppmt) override {
        if (!ppmt) return E_POINTER;
        auto* mt = static_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
        if (!mt) return E_OUTOFMEMORY;
        EnterCriticalSection(&m_cs);
        HRESULT hr = CopyMediaType(mt, &m_mt);
        LeaveCriticalSection(&m_cs);
        if (FAILED(hr)) { CoTaskMemFree(mt); return hr; }
        *ppmt = mt;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetNumberOfCapabilities(int* piCount, int* piSize) override {
        if (!piCount || !piSize) return E_POINTER;
        *piCount = 2;
        *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override {
        if (!ppmt || !pSCC) return E_POINTER;
        if (iIndex < 0 || iIndex > 1) return S_FALSE;
        auto* mt = static_cast<AM_MEDIA_TYPE*>(CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE)));
        if (!mt) return E_OUTOFMEMORY;
        if (!BuildMediaType(iIndex, mt)) { CoTaskMemFree(mt); return E_OUTOFMEMORY; }
        *ppmt = mt;
        auto* caps = reinterpret_cast<VIDEO_STREAM_CONFIG_CAPS*>(pSCC);
        std::memset(caps, 0, sizeof(VIDEO_STREAM_CONFIG_CAPS));
        caps->guid = FORMAT_VideoInfo;
        caps->VideoStandard = AnalogVideo_None;
        caps->InputSize = { CAM_W, CAM_H };
        caps->MinCroppingSize = { CAM_W, CAM_H };
        caps->MaxCroppingSize = { CAM_W, CAM_H };
        caps->CropGranularityX = 1;
        caps->CropGranularityY = 1;
        caps->MinOutputSize = { CAM_W, CAM_H };
        caps->MaxOutputSize = { CAM_W, CAM_H };
        caps->OutputGranularityX = 1;
        caps->OutputGranularityY = 1;
        caps->MinFrameInterval = 166666; // 60 fps
        caps->MaxFrameInterval = 666666; // 15 fps
        caps->MinBitsPerSecond = 1000000;
        caps->MaxBitsPerSecond = 500000000;
        return S_OK;
    }

    // IKsPropertySet (identifies pin as PIN_CATEGORY_CAPTURE)
    HRESULT STDMETHODCALLTYPE Set(REFGUID, DWORD, LPVOID, DWORD, LPVOID, DWORD) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID, DWORD, LPVOID pPropData, DWORD cbPropData, DWORD* pcbReturned) override {
        if (guidPropSet != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (dwPropID != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (pcbReturned) *pcbReturned = sizeof(GUID);
        if (!pPropData) return S_OK;
        if (cbPropData < sizeof(GUID)) return E_UNEXPECTED;
        *reinterpret_cast<GUID*>(pPropData) = PIN_CATEGORY_CAPTURE;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QuerySupported(REFGUID guidPropSet, DWORD dwPropID, DWORD* pTypeSupport) override {
        if (guidPropSet != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (dwPropID != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (pTypeSupport) *pTypeSupport = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }

private:
    static DWORD WINAPI WorkerThreadProc(LPVOID param);
    void RunWorker();
};

// ----------------------------------------------------------------------------
// DirectShow Source Filter (IBaseFilter + IAMFilterMiscFlags)
// ----------------------------------------------------------------------------
class OneControllFilter final : public IBaseFilter, public IAMFilterMiscFlags {
    std::atomic<long> m_ref{ 1 };
    CRITICAL_SECTION m_cs;
    FILTER_STATE m_state = State_Stopped;
    IFilterGraph* m_graph = nullptr;
    IReferenceClock* m_clock = nullptr;
    wchar_t m_name[128] = L"OneControll Camera";
    OneControllPin* m_pin = nullptr;

public:
    OneControllFilter() {
        ++g_dllRefCount;
        InitializeCriticalSection(&m_cs);
        m_pin = new OneControllPin(this);
    }
    ~OneControllFilter() {
        if (m_pin) {
            m_pin->StopStreaming();
            m_pin->Release();
            m_pin = nullptr;
        }
        if (m_clock) m_clock->Release();
        DeleteCriticalSection(&m_cs);
        --g_dllRefCount;
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPersist || riid == IID_IMediaFilter || riid == IID_IBaseFilter) {
            *ppv = static_cast<IBaseFilter*>(this);
            AddRef();
            return S_OK;
        }
        if (riid == IID_IAMFilterMiscFlags) {
            *ppv = static_cast<IAMFilterMiscFlags*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++m_ref; }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --m_ref;
        if (r == 0) delete this;
        return r;
    }

    // IPersist
    HRESULT STDMETHODCALLTYPE GetClassID(CLSID* pClassID) override {
        if (!pClassID) return E_POINTER;
        *pClassID = CLSID_OneControllDShowCam;
        return S_OK;
    }

    // IMediaFilter
    HRESULT STDMETHODCALLTYPE Stop() override {
        EnterCriticalSection(&m_cs);
        m_state = State_Stopped;
        LeaveCriticalSection(&m_cs);
        if (m_pin) m_pin->StopStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Pause() override {
        EnterCriticalSection(&m_cs);
        m_state = State_Paused;
        LeaveCriticalSection(&m_cs);
        if (m_pin) m_pin->PauseStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Run(REFERENCE_TIME) override {
        EnterCriticalSection(&m_cs);
        m_state = State_Running;
        LeaveCriticalSection(&m_cs);
        if (m_pin) m_pin->StartStreaming();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetState(DWORD, FILTER_STATE* State) override {
        if (!State) return E_POINTER;
        EnterCriticalSection(&m_cs);
        *State = m_state;
        LeaveCriticalSection(&m_cs);
        return m_state == State_Paused ? VFW_S_CANT_CUE : S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetSyncSource(IReferenceClock* pClock) override {
        EnterCriticalSection(&m_cs);
        if (m_clock) m_clock->Release();
        m_clock = pClock;
        if (m_clock) m_clock->AddRef();
        LeaveCriticalSection(&m_cs);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetSyncSource(IReferenceClock** pClock) override {
        if (!pClock) return E_POINTER;
        EnterCriticalSection(&m_cs);
        *pClock = m_clock;
        if (m_clock) m_clock->AddRef();
        LeaveCriticalSection(&m_cs);
        return S_OK;
    }

    // IBaseFilter
    HRESULT STDMETHODCALLTYPE EnumPins(IEnumPins** ppEnum) override {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new EnumPinsImpl(m_pin, 0);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE FindPin(LPCWSTR Id, IPin** ppPin) override {
        if (!ppPin) return E_POINTER;
        if (Id && wcscmp(Id, L"Capture") == 0 && m_pin) {
            *ppPin = m_pin;
            m_pin->AddRef();
            return S_OK;
        }
        *ppPin = nullptr;
        return VFW_E_NOT_FOUND;
    }
    HRESULT STDMETHODCALLTYPE QueryFilterInfo(FILTER_INFO* pInfo) override {
        if (!pInfo) return E_POINTER;
        wcscpy_s(pInfo->achName, m_name);
        pInfo->pGraph = m_graph;
        if (m_graph) m_graph->AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE JoinFilterGraph(IFilterGraph* pGraph, LPCWSTR pName) override {
        EnterCriticalSection(&m_cs);
        m_graph = pGraph;
        if (pName) wcsncpy_s(m_name, pName, _TRUNCATE);
        LeaveCriticalSection(&m_cs);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE QueryVendorInfo(LPWSTR* pVendorInfo) override {
        if (!pVendorInfo) return E_POINTER;
        const wchar_t* v = L"OneControll";
        *pVendorInfo = static_cast<LPWSTR>(CoTaskMemAlloc((wcslen(v) + 1) * sizeof(wchar_t)));
        if (!*pVendorInfo) return E_OUTOFMEMORY;
        wcscpy_s(*pVendorInfo, wcslen(v) + 1, v);
        return S_OK;
    }

    // IAMFilterMiscFlags
    ULONG STDMETHODCALLTYPE GetMiscFlags() override {
        return AM_FILTER_MISC_FLAGS_IS_SOURCE;
    }
};

// ----------------------------------------------------------------------------
// OneControllPin Implementation
// ----------------------------------------------------------------------------
OneControllPin::OneControllPin(OneControllFilter* filter) : m_filter(filter) {
    ++g_dllRefCount;
    InitializeCriticalSection(&m_cs);
    BuildMediaType(0, &m_mt);
    m_isNv12 = true;
}

OneControllPin::~OneControllPin() {
    StopStreaming();
    Disconnect();
    FreeMediaTypeData(m_mt);
    DeleteCriticalSection(&m_cs);
    --g_dllRefCount;
}

HRESULT STDMETHODCALLTYPE OneControllPin::QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    if (riid == IID_IUnknown || riid == IID_IPin) {
        *ppv = static_cast<IPin*>(this);
        AddRef();
        return S_OK;
    }
    if (riid == IID_IAMStreamConfig) {
        *ppv = static_cast<IAMStreamConfig*>(this);
        AddRef();
        return S_OK;
    }
    if (riid == IID_IKsPropertySet) {
        *ppv = static_cast<IKsPropertySet*>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

HRESULT STDMETHODCALLTYPE OneControllPin::Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) {
    if (!pReceivePin) return E_POINTER;
    EnterCriticalSection(&m_cs);
    if (m_connected) {
        LeaveCriticalSection(&m_cs);
        return VFW_E_ALREADY_CONNECTED;
    }

    AM_MEDIA_TYPE chosen{};
    bool accepted = false;
    if (pmt && QueryAccept(pmt) == S_OK) {
        CopyMediaType(&chosen, pmt);
        if (SUCCEEDED(pReceivePin->ReceiveConnection(this, &chosen))) {
            accepted = true;
        } else {
            FreeMediaTypeData(chosen);
        }
    }
    if (!accepted) {
        for (int idx = 0; idx < 2 && !accepted; ++idx) {
            if (!BuildMediaType(idx, &chosen)) continue;
            if (SUCCEEDED(pReceivePin->ReceiveConnection(this, &chosen))) {
                accepted = true;
            } else {
                FreeMediaTypeData(chosen);
            }
        }
    }
    if (!accepted) {
        LeaveCriticalSection(&m_cs);
        return VFW_E_NO_ACCEPTABLE_TYPES;
    }

    IMemInputPin* memIn = nullptr;
    HRESULT hr = pReceivePin->QueryInterface(IID_IMemInputPin, reinterpret_cast<void**>(&memIn));
    if (FAILED(hr) || !memIn) {
        pReceivePin->Disconnect();
        FreeMediaTypeData(chosen);
        LeaveCriticalSection(&m_cs);
        return VFW_E_NO_TRANSPORT;
    }

    IMemAllocator* alloc = nullptr;
    hr = memIn->GetAllocator(&alloc);
    if (FAILED(hr) || !alloc) {
        hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER,
                              IID_IMemAllocator, reinterpret_cast<void**>(&alloc));
    }
    if (FAILED(hr) || !alloc) {
        memIn->Release();
        pReceivePin->Disconnect();
        FreeMediaTypeData(chosen);
        LeaveCriticalSection(&m_cs);
        return E_OUTOFMEMORY;
    }

    ALLOCATOR_PROPERTIES req{}, actual{};
    req.cBuffers = 3;
    req.cbBuffer = chosen.lSampleSize > 0 ? chosen.lSampleSize : RGB24_SIZE;
    req.cbAlign = 16;
    alloc->SetProperties(&req, &actual);
    memIn->NotifyAllocator(alloc, FALSE);

    FreeMediaTypeData(m_mt);
    m_mt = chosen;
    m_isNv12 = (m_mt.subtype == MEDIASUBTYPE_NV12);
    m_connected = pReceivePin;
    m_connected->AddRef();
    m_memInput = memIn;
    m_allocator = alloc;
    LeaveCriticalSection(&m_cs);
    return S_OK;
}

HRESULT STDMETHODCALLTYPE OneControllPin::Disconnect() {
    StopStreaming();
    EnterCriticalSection(&m_cs);
    if (m_allocator) { m_allocator->Decommit(); m_allocator->Release(); m_allocator = nullptr; }
    if (m_memInput) { m_memInput->Release(); m_memInput = nullptr; }
    if (m_connected) { m_connected->Release(); m_connected = nullptr; }
    LeaveCriticalSection(&m_cs);
    return S_OK;
}

HRESULT STDMETHODCALLTYPE OneControllPin::ConnectedTo(IPin** pPin) {
    if (!pPin) return E_POINTER;
    EnterCriticalSection(&m_cs);
    *pPin = m_connected;
    if (m_connected) m_connected->AddRef();
    LeaveCriticalSection(&m_cs);
    return *pPin ? S_OK : VFW_E_NOT_CONNECTED;
}

HRESULT STDMETHODCALLTYPE OneControllPin::ConnectionMediaType(AM_MEDIA_TYPE* pmt) {
    if (!pmt) return E_POINTER;
    EnterCriticalSection(&m_cs);
    if (!m_connected) {
        LeaveCriticalSection(&m_cs);
        return VFW_E_NOT_CONNECTED;
    }
    HRESULT hr = CopyMediaType(pmt, &m_mt);
    LeaveCriticalSection(&m_cs);
    return hr;
}

HRESULT STDMETHODCALLTYPE OneControllPin::QueryPinInfo(PIN_INFO* pInfo) {
    if (!pInfo) return E_POINTER;
    pInfo->pFilter = m_filter;
    if (m_filter) m_filter->AddRef();
    pInfo->dir = PINDIR_OUTPUT;
    wcscpy_s(pInfo->achName, L"Capture");
    return S_OK;
}

void OneControllPin::StartStreaming() {
    m_paused.store(false);
    EnterCriticalSection(&m_cs);
    if (!m_connected || !m_allocator || !m_memInput) {
        LeaveCriticalSection(&m_cs);
        return;
    }
    m_allocator->Commit();
    if (!m_thread) {
        m_stop.store(false);
        m_thread = CreateThread(nullptr, 0, WorkerThreadProc, this, 0, nullptr);
    }
    LeaveCriticalSection(&m_cs);
}

void OneControllPin::PauseStreaming() {
    m_paused.store(true);
    EnterCriticalSection(&m_cs);
    if (m_allocator) m_allocator->Commit();
    LeaveCriticalSection(&m_cs);
}

void OneControllPin::StopStreaming() {
    m_stop.store(true);
    m_paused.store(false);
    HANDLE t = nullptr;
    EnterCriticalSection(&m_cs);
    t = m_thread;
    m_thread = nullptr;
    if (m_allocator) m_allocator->Decommit();
    LeaveCriticalSection(&m_cs);
    if (t) {
        WaitForSingleObject(t, 2000);
        CloseHandle(t);
    }
}

DWORD WINAPI OneControllPin::WorkerThreadProc(LPVOID param) {
    static_cast<OneControllPin*>(param)->RunWorker();
    return 0;
}

void OneControllPin::RunWorker() {
    timeBeginPeriod(1);
    ShmReader shm;
    auto* nv12Buf = new uint8_t[NV12_SIZE];
    FillStandbyNv12(nv12Buf);

    REFERENCE_TIME pts = 0;
    int32_t lastSeq = -1;
    DWORD lastTick = GetTickCount();

    while (!m_stop.load()) {
        if (m_paused.load()) {
            Sleep(10);
            continue;
        }
        IMemAllocator* alloc = nullptr;
        IMemInputPin* memIn = nullptr;
        bool isNv12 = true;
        EnterCriticalSection(&m_cs);
        alloc = m_allocator;
        memIn = m_memInput;
        isNv12 = m_isNv12;
        if (alloc) alloc->AddRef();
        if (memIn) memIn->AddRef();
        LeaveCriticalSection(&m_cs);

        if (!alloc || !memIn) {
            if (alloc) alloc->Release();
            if (memIn) memIn->Release();
            Sleep(15);
            continue;
        }

        // Wait up to 33ms for a fresh phone frame (low-latency wakeup on new seq)
        int32_t seq = lastSeq;
        bool gotLive = false;
        for (int spin = 0; spin < 16 && !m_stop.load(); ++spin) {
            gotLive = shm.ReadNv12(nv12Buf, seq);
            if (gotLive && seq != lastSeq) break;
            if (GetTickCount() - lastTick >= 33) break;
            Sleep(2);
        }
        lastSeq = seq;
        lastTick = GetTickCount();

        IMediaSample* sample = nullptr;
        if (SUCCEEDED(alloc->GetBuffer(&sample, nullptr, nullptr, 0)) && sample) {
            BYTE* dst = nullptr;
            if (SUCCEEDED(sample->GetPointer(&dst)) && dst) {
                long cap = sample->GetSize();
                if (isNv12 && cap >= NV12_SIZE) {
                    if (!gotLive) FillStandbyNv12(nv12Buf);
                    std::memcpy(dst, nv12Buf, NV12_SIZE);
                    sample->SetActualDataLength(NV12_SIZE);
                } else if (!isNv12 && cap >= RGB24_SIZE) {
                    if (gotLive) {
                        ConvertNv12ToBgr24BottomUp(nv12Buf, dst);
                    } else {
                        FillStandbyBgr24(dst);
                    }
                    sample->SetActualDataLength(RGB24_SIZE);
                }
                REFERENCE_TIME stopTime = pts + FRAME_DURATION_30FPS;
                sample->SetTime(&pts, &stopTime);
                sample->SetSyncPoint(TRUE);
                pts = stopTime;
                memIn->Receive(sample);
            }
            sample->Release();
        }
        memIn->Release();
        alloc->Release();
    }

    delete[] nv12Buf;
    timeEndPeriod(1);
}

// ----------------------------------------------------------------------------
// COM Class Factory & Registration (DllRegisterServer / DllUnregisterServer)
// ----------------------------------------------------------------------------
class ClassFactoryImpl final : public IClassFactory {
    std::atomic<long> m_ref{ 1 };
public:
    ClassFactoryImpl() { ++g_dllRefCount; }
    ~ClassFactoryImpl() { --g_dllRefCount; }
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) {
            *ppv = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++m_ref; }
    ULONG STDMETHODCALLTYPE Release() override {
        long r = --m_ref;
        if (r == 0) delete this;
        return r;
    }
    HRESULT STDMETHODCALLTYPE CreateInstance(IUnknown* pUnkOuter, REFIID riid, void** ppv) override {
        if (pUnkOuter) return CLASS_E_NOAGGREGATION;
        auto* f = new OneControllFilter();
        HRESULT hr = f->QueryInterface(riid, ppv);
        f->Release();
        return hr;
    }
    HRESULT STDMETHODCALLTYPE LockServer(BOOL fLock) override {
        if (fLock) ++g_dllRefCount; else --g_dllRefCount;
        return S_OK;
    }
};

BOOL APIENTRY DllMain(HMODULE hModule, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        g_hModule = hModule;
        DisableThreadLibraryCalls(hModule);
    }
    return TRUE;
}

extern "C" HRESULT STDAPICALLTYPE DllCanUnloadNow() {
    return g_dllRefCount.load() == 0 ? S_OK : S_FALSE;
}

extern "C" HRESULT STDAPICALLTYPE DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv) {
    if (rclsid != CLSID_OneControllDShowCam) return CLASS_E_CLASSNOTAVAILABLE;
    auto* cf = new ClassFactoryImpl();
    HRESULT hr = cf->QueryInterface(riid, ppv);
    cf->Release();
    return hr;
}

extern "C" HRESULT STDAPICALLTYPE DllRegisterServer() {
    wchar_t dllPath[MAX_PATH] = {};
    if (!GetModuleFileNameW(g_hModule, dllPath, MAX_PATH)) return E_FAIL;

    // 1. Register COM CLSID under HKLM\SOFTWARE\Classes\CLSID\{...}
    wchar_t keyPath[256];
    wsprintfW(keyPath, L"SOFTWARE\\Classes\\CLSID\\%s", VCAM_CLSID_STR);
    HKEY hKey = nullptr;
    if (RegCreateKeyExW(HKEY_LOCAL_MACHINE, keyPath, 0, nullptr, 0, KEY_WRITE, nullptr, &hKey, nullptr) != ERROR_SUCCESS) {
        return E_ACCESSDENIED;
    }
    RegSetValueExW(hKey, nullptr, 0, REG_SZ, reinterpret_cast<const BYTE*>(VCAM_FRIENDLY_NAME),
                   static_cast<DWORD>((wcslen(VCAM_FRIENDLY_NAME) + 1) * sizeof(wchar_t)));
    HKEY hInproc = nullptr;
    if (RegCreateKeyExW(hKey, L"InprocServer32", 0, nullptr, 0, KEY_WRITE, nullptr, &hInproc, nullptr) == ERROR_SUCCESS) {
        RegSetValueExW(hInproc, nullptr, 0, REG_SZ, reinterpret_cast<const BYTE*>(dllPath),
                       static_cast<DWORD>((wcslen(dllPath) + 1) * sizeof(wchar_t)));
        const wchar_t* tm = L"Both";
        RegSetValueExW(hInproc, L"ThreadingModel", 0, REG_SZ, reinterpret_cast<const BYTE*>(tm),
                       static_cast<DWORD>((wcslen(tm) + 1) * sizeof(wchar_t)));
        RegCloseKey(hInproc);
    }
    RegCloseKey(hKey);

    // 2. Register in DirectShow Video Capture Devices category via IFilterMapper2
    HRESULT co = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    IFilterMapper2* mapper = nullptr;
    HRESULT hr = CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_IFilterMapper2, reinterpret_cast<void**>(&mapper));
    if (SUCCEEDED(hr) && mapper) {
        REGPINTYPES pinTypes[2] = {
            { &MEDIATYPE_Video, &MEDIASUBTYPE_NV12 },
            { &MEDIATYPE_Video, &MEDIASUBTYPE_RGB24 },
        };
        REGFILTERPINS2 pin = {};
        pin.dwFlags = REG_PINFLAG_B_OUTPUT;
        pin.cInstances = 1;
        pin.nMediaTypes = 2;
        pin.lpMediaType = pinTypes;
        pin.clsPinCategory = &PIN_CATEGORY_CAPTURE;

        REGFILTER2 rf2 = {};
        rf2.dwVersion = 2;
        rf2.dwMerit = MERIT_DO_NOT_USE;
        rf2.cPins2 = 1;
        rf2.rgPins2 = &pin;

        hr = mapper->RegisterFilter(
            CLSID_OneControllDShowCam,
            VCAM_FRIENDLY_NAME,
            nullptr,
            &CLSID_VideoInputDeviceCategory,
            VCAM_FRIENDLY_NAME,
            &rf2);
        mapper->Release();
    }
    if (SUCCEEDED(co)) CoUninitialize();
    return hr;
}

extern "C" HRESULT STDAPICALLTYPE DllUnregisterServer() {
    HRESULT co = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    IFilterMapper2* mapper = nullptr;
    if (SUCCEEDED(CoCreateInstance(CLSID_FilterMapper2, nullptr, CLSCTX_INPROC_SERVER,
                                   IID_IFilterMapper2, reinterpret_cast<void**>(&mapper))) && mapper) {
        mapper->UnregisterFilter(&CLSID_VideoInputDeviceCategory, VCAM_FRIENDLY_NAME, CLSID_OneControllDShowCam);
        mapper->Release();
    }
    if (SUCCEEDED(co)) CoUninitialize();

    wchar_t keyPath[256];
    wsprintfW(keyPath, L"SOFTWARE\\Classes\\CLSID\\%s", VCAM_CLSID_STR);
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, keyPath);
    return S_OK;
}
