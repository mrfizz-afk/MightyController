// OneControll Native Windows 11 Virtual Camera (Media Foundation COM Media Source DLL)
// Exposes "OneControll Camera" (1280x720 NV12 @ 30 FPS) to Discord, Messenger, Zoom, Teams, and Windows Camera
// via MFCreateVirtualCamera + Shared Memory IPC (Global\OneControllCamShm).

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <initguid.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mferror.h>
#include <mfvirtualcamera.h>
#include <ks.h>
#include <ksmedia.h>
#include <ksproxy.h>
#include <shlwapi.h>
#include <mmsystem.h>
#include <atomic>
#include <thread>
#include <mutex>
#include <cstring>

#pragma comment(lib, "mfplat.lib")
#pragma comment(lib, "mfuuid.lib")
#pragma comment(lib, "mf.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "shlwapi.lib")
#pragma comment(lib, "winmm.lib")

// {7E4A91B2-5C3D-4F18-9A62-1D8E3B5F7A21}
DEFINE_GUID(CLSID_OneControllVCam,
    0x7e4a91b2, 0x5c3d, 0x4f18, 0x9a, 0x62, 0x1d, 0x8e, 0x3b, 0x5f, 0x7a, 0x21);

static const wchar_t* kClsidStr = L"{7E4A91B2-5C3D-4F18-9A62-1D8E3B5F7A21}";
static const wchar_t* kShmFilePath = L"C:\\ProgramData\\OneControll\\cam_shm.bin";

static constexpr UINT32 kCamWidth  = 1280;
static constexpr UINT32 kCamHeight = 720;
static constexpr UINT32 kCamFps    = 30;
static constexpr UINT32 kNv12Size  = kCamWidth * kCamHeight * 3 / 2;

#pragma pack(push, 1)
struct OneControllShm {
    volatile LONG seq;
    UINT32 width;
    UINT32 height;
    UINT32 active;
    volatile LONG front_idx; // 0 or 1 — atomic double-buffer index (eliminates flickering/tearing!)
    UINT8  nv12[2][kNv12Size];
};
#pragma pack(pop)

static HMODULE g_hModule = nullptr;
static std::atomic<LONG> g_dllRefCount{0};

static HRESULT CreateNv12MediaType(IMFMediaType** ppType) {
    IMFMediaType* pType = nullptr;
    HRESULT hr = MFCreateMediaType(&pType);
    if (FAILED(hr)) return hr;

    pType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    pType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12);
    pType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    pType->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
    pType->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT601);
    pType->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_0_255);
    MFSetAttributeSize(pType, MF_MT_FRAME_SIZE, kCamWidth, kCamHeight);
    MFSetAttributeRatio(pType, MF_MT_FRAME_RATE, kCamFps, 1);
    MFSetAttributeRatio(pType, MF_MT_FRAME_RATE_RANGE_MIN, kCamFps, 1);
    MFSetAttributeRatio(pType, MF_MT_FRAME_RATE_RANGE_MAX, kCamFps, 1);
    MFSetAttributeRatio(pType, MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    pType->SetUINT32(MF_MT_DEFAULT_STRIDE, kCamWidth);
    pType->SetUINT32(MF_MT_SAMPLE_SIZE, kNv12Size);

    *ppType = pType;
    return S_OK;
}

class OneControllSource;

// ============================================================================
// Media Stream (IMFMediaStream2 + IKsControl)
// ============================================================================
class OneControllStream : public IMFMediaStream2, public IKsControl {
public:
    OneControllStream(OneControllSource* pSource, IMFStreamDescriptor* pSD);
    ~OneControllStream();

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // IMFMediaEventGenerator
    STDMETHODIMP GetEvent(DWORD dwFlags, IMFMediaEvent** ppEvent) override;
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* pCallback, IUnknown* punkState) override;
    STDMETHODIMP EndGetEvent(IMFAsyncResult* pResult, IMFMediaEvent** ppEvent) override;
    STDMETHODIMP QueueEvent(MediaEventType met, REFGUID guidExtendedType, HRESULT hrStatus, const PROPVARIANT* pvValue) override;

    // IMFMediaStream
    STDMETHODIMP GetMediaSource(IMFMediaSource** ppMediaSource) override;
    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** ppStreamDescriptor) override;
    STDMETHODIMP RequestSample(IUnknown* pToken) override;

    // IMFMediaStream2
    STDMETHODIMP SetStreamState(MF_STREAM_STATE value) override;
    STDMETHODIMP GetStreamState(MF_STREAM_STATE* value) override;

    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY Property, ULONG PropertyLength, LPVOID PropertyData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }
    STDMETHODIMP KsMethod(PKSMETHOD Method, ULONG MethodLength, LPVOID MethodData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }
    STDMETHODIMP KsEvent(PKSEVENT Event, ULONG EventLength, LPVOID EventData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }

    HRESULT Start(const PROPVARIANT* pvarStartPosition);
    HRESULT Stop();
    HRESULT Shutdown();

private:
    void OpenSharedMemory();
    void CloseSharedMemory();
    void FillFrame(BYTE* dst);

    std::atomic<ULONG> m_refCount{1};
    std::mutex m_mutex;
    OneControllSource* m_pSource = nullptr;
    IMFStreamDescriptor* m_pSD = nullptr;
    IMFMediaEventQueue* m_pEventQueue = nullptr;
    MF_STREAM_STATE m_state = MF_STREAM_STATE_STOPPED;
    bool m_shutdown = false;

    HANDLE m_hFile = INVALID_HANDLE_VALUE;
    HANDLE m_hMap = nullptr;
    const OneControllShm* m_pShm = nullptr;
    LONGLONG m_frameIndex = 0;
    ULONGLONG m_startTickMs = 0;
    LONG m_lastSeq = -1;
    bool m_timerActive = false;
};

// ============================================================================
// Media Source (IMFMediaSourceEx + IMFGetService + IKsControl)
// ============================================================================
class OneControllSource : public IMFMediaSourceEx, public IMFGetService, public IKsControl {
public:
    OneControllSource();
    ~OneControllSource();

    HRESULT Initialize();

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // IMFMediaEventGenerator
    STDMETHODIMP GetEvent(DWORD dwFlags, IMFMediaEvent** ppEvent) override;
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* pCallback, IUnknown* punkState) override;
    STDMETHODIMP EndGetEvent(IMFAsyncResult* pResult, IMFMediaEvent** ppEvent) override;
    STDMETHODIMP QueueEvent(MediaEventType met, REFGUID guidExtendedType, HRESULT hrStatus, const PROPVARIANT* pvValue) override;

    // IMFMediaSource
    STDMETHODIMP GetCharacteristics(DWORD* pdwCharacteristics) override;
    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** ppPresentationDescriptor) override;
    STDMETHODIMP Start(IMFPresentationDescriptor* pPresentationDescriptor, const GUID* pguidTimeFormat, const PROPVARIANT* pvarStartPosition) override;
    STDMETHODIMP Stop() override;
    STDMETHODIMP Pause() override;
    STDMETHODIMP Shutdown() override;

    // IMFMediaSourceEx
    STDMETHODIMP GetSourceAttributes(IMFAttributes** ppAttributes) override;
    STDMETHODIMP GetStreamAttributes(DWORD dwStreamIdentifier, IMFAttributes** ppAttributes) override;
    STDMETHODIMP SetD3DManager(IUnknown* pManager) override { return S_OK; }

    // IMFGetService
    STDMETHODIMP GetService(REFGUID guidService, REFIID riid, LPVOID* ppvObject) override;

    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY Property, ULONG PropertyLength, LPVOID PropertyData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }
    STDMETHODIMP KsMethod(PKSMETHOD Method, ULONG MethodLength, LPVOID MethodData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }
    STDMETHODIMP KsEvent(PKSEVENT Event, ULONG EventLength, LPVOID EventData, ULONG DataLength, ULONG* BytesReturned) override { return E_NOTIMPL; }

private:
    std::atomic<ULONG> m_refCount{1};
    std::mutex m_mutex;
    IMFMediaEventQueue* m_pEventQueue = nullptr;
    IMFPresentationDescriptor* m_pPD = nullptr;
    IMFAttributes* m_pSourceAttrs = nullptr;
    IMFAttributes* m_pStreamAttrs = nullptr;
    OneControllStream* m_pStream = nullptr;
    bool m_shutdown = false;
};

// ============================================================================
// OneControllStream Implementation
// ============================================================================
OneControllStream::OneControllStream(OneControllSource* pSource, IMFStreamDescriptor* pSD)
    : m_pSource(pSource), m_pSD(pSD) {
    g_dllRefCount++;
    if (m_pSource) m_pSource->AddRef();
    if (m_pSD) m_pSD->AddRef();
    MFCreateEventQueue(&m_pEventQueue);
}

OneControllStream::~OneControllStream() {
    if (m_timerActive) {
        timeEndPeriod(1);
        m_timerActive = false;
    }
    CloseSharedMemory();
    if (m_pEventQueue) m_pEventQueue->Release();
    if (m_pSD) m_pSD->Release();
    if (m_pSource) m_pSource->Release();
    g_dllRefCount--;
}

void OneControllStream::OpenSharedMemory() {
    if (m_pShm) return;
    m_hFile = CreateFileW(
        kShmFilePath,
        GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        nullptr,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        nullptr);
    if (m_hFile == INVALID_HANDLE_VALUE) return;
    m_hMap = CreateFileMappingW(m_hFile, nullptr, PAGE_READONLY, 0, sizeof(OneControllShm), nullptr);
    if (m_hMap) {
        m_pShm = static_cast<const OneControllShm*>(
            MapViewOfFile(m_hMap, FILE_MAP_READ, 0, 0, sizeof(OneControllShm)));
    }
}

void OneControllStream::CloseSharedMemory() {
    if (m_pShm) {
        UnmapViewOfFile(m_pShm);
        m_pShm = nullptr;
    }
    if (m_hMap) {
        CloseHandle(m_hMap);
        m_hMap = nullptr;
    }
    if (m_hFile != INVALID_HANDLE_VALUE) {
        CloseHandle(m_hFile);
        m_hFile = INVALID_HANDLE_VALUE;
    }
}

void OneControllStream::FillFrame(BYTE* dst) {
    if (!m_pShm) OpenSharedMemory();
    if (m_pShm && m_pShm->active == 1 && m_pShm->width == kCamWidth && m_pShm->height == kCamHeight) {
        // Aligned 32-bit volatile read on x64 is atomic and safe on PAGE_READONLY shared memory
        LONG idx = m_pShm->front_idx;
        MemoryBarrier();
        idx = (idx == 1) ? 1 : 0;
        std::memcpy(dst, m_pShm->nv12[idx], kNv12Size);
        return;
    }
    // Visible OneControll standby slate (#0E1116 ground with a centered teal accent bar so
    // Discord/Zoom always shows an unmistakable live signal even before phone camera starts)
    std::memset(dst, 24, kCamWidth * kCamHeight);
    BYTE* uv = dst + (kCamWidth * kCamHeight);
    for (UINT32 i = 0; i < kCamWidth * kCamHeight / 2; i += 2) {
        uv[i] = 132;
        uv[i + 1] = 124;
    }
    // Centered teal bar (NV12 #2DD4BF -> Y=168, U=120, V=62)
    for (UINT32 y = 340; y < 380; ++y) {
        std::memset(dst + y * kCamWidth + 440, 168, 400);
        if ((y & 1) == 0) {
            BYTE* uvRow = uv + (y / 2) * kCamWidth + 440;
            for (UINT32 x = 0; x < 400; x += 2) {
                uvRow[x] = 120;
                uvRow[x + 1] = 62;
            }
        }
    }
}

STDMETHODIMP OneControllStream::QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    if (riid == IID_IUnknown || riid == IID_IMFMediaEventGenerator ||
        riid == IID_IMFMediaStream || riid == IID_IMFMediaStream2) {
        *ppv = static_cast<IMFMediaStream2*>(this);
        AddRef();
        return S_OK;
    }
    if (riid == __uuidof(IKsControl)) {
        *ppv = static_cast<IKsControl*>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) OneControllStream::AddRef() { return ++m_refCount; }
STDMETHODIMP_(ULONG) OneControllStream::Release() {
    ULONG c = --m_refCount;
    if (c == 0) delete this;
    return c;
}

STDMETHODIMP OneControllStream::GetEvent(DWORD dwFlags, IMFMediaEvent** ppEvent) {
    return m_pEventQueue ? m_pEventQueue->GetEvent(dwFlags, ppEvent) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllStream::BeginGetEvent(IMFAsyncCallback* pCallback, IUnknown* punkState) {
    return m_pEventQueue ? m_pEventQueue->BeginGetEvent(pCallback, punkState) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllStream::EndGetEvent(IMFAsyncResult* pResult, IMFMediaEvent** ppEvent) {
    return m_pEventQueue ? m_pEventQueue->EndGetEvent(pResult, ppEvent) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllStream::QueueEvent(MediaEventType met, REFGUID guidExtendedType, HRESULT hrStatus, const PROPVARIANT* pvValue) {
    return m_pEventQueue ? m_pEventQueue->QueueEventParamVar(met, guidExtendedType, hrStatus, pvValue) : MF_E_SHUTDOWN;
}

STDMETHODIMP OneControllStream::GetMediaSource(IMFMediaSource** ppMediaSource) {
    if (!ppMediaSource) return E_POINTER;
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown || !m_pSource) return MF_E_SHUTDOWN;
    *ppMediaSource = m_pSource;
    m_pSource->AddRef();
    return S_OK;
}

STDMETHODIMP OneControllStream::GetStreamDescriptor(IMFStreamDescriptor** ppStreamDescriptor) {
    if (!ppStreamDescriptor) return E_POINTER;
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown || !m_pSD) return MF_E_SHUTDOWN;
    *ppStreamDescriptor = m_pSD;
    m_pSD->AddRef();
    return S_OK;
}

STDMETHODIMP OneControllStream::SetStreamState(MF_STREAM_STATE value) {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    m_state = value;
    return S_OK;
}

STDMETHODIMP OneControllStream::GetStreamState(MF_STREAM_STATE* value) {
    if (!value) return E_POINTER;
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    *value = m_state;
    return S_OK;
}

HRESULT OneControllStream::Start(const PROPVARIANT* pvarStartPosition) {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    m_state = MF_STREAM_STATE_RUNNING;
    m_frameIndex = 0;
    m_lastSeq = -1;
    m_startTickMs = GetTickCount64();
    if (!m_timerActive) {
        timeBeginPeriod(1);
        m_timerActive = true;
    }
    OpenSharedMemory();
    return m_pEventQueue->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, pvarStartPosition);
}

HRESULT OneControllStream::Stop() {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    m_state = MF_STREAM_STATE_STOPPED;
    if (m_timerActive) {
        timeEndPeriod(1);
        m_timerActive = false;
    }
    return m_pEventQueue->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr);
}

HRESULT OneControllStream::Shutdown() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_shutdown = true;
    m_state = MF_STREAM_STATE_STOPPED;
    if (m_timerActive) {
        timeEndPeriod(1);
        m_timerActive = false;
    }
    CloseSharedMemory();
    if (m_pEventQueue) m_pEventQueue->Shutdown();
    return S_OK;
}

STDMETHODIMP OneControllStream::RequestSample(IUnknown* pToken) {
    bool hasNewLiveFrame = false;
    {
        std::lock_guard<std::mutex> lock(m_mutex);
        if (m_shutdown) return MF_E_SHUTDOWN;
        if (m_state != MF_STREAM_STATE_RUNNING) return MF_E_INVALIDREQUEST;
        if (!m_pShm) OpenSharedMemory();
        if (m_pShm && m_pShm->active == 1) {
            LONG curSeq = m_pShm->seq;
            if (curSeq != m_lastSeq) {
                hasNewLiveFrame = true;
                m_lastSeq = curSeq;
            }
        }
    }

    // Deliver fresh live camera frames immediately; only pace duplicate/standby frames at 30 FPS
    if (!hasNewLiveFrame) {
        ULONGLONG targetMs = m_startTickMs + (ULONGLONG)(m_frameIndex * 1000 / kCamFps);
        ULONGLONG nowMs = GetTickCount64();
        if (targetMs > nowMs && (targetMs - nowMs) < 50) {
            Sleep((DWORD)(targetMs - nowMs));
        }
    } else {
        m_startTickMs = GetTickCount64();
        m_frameIndex = 0;
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    if (m_state != MF_STREAM_STATE_RUNNING) return MF_E_INVALIDREQUEST;

    IMFSample* pSample = nullptr;
    IMFMediaBuffer* pBuffer = nullptr;
    HRESULT hr = MFCreateSample(&pSample);
    if (SUCCEEDED(hr)) hr = MFCreateMemoryBuffer(kNv12Size, &pBuffer);
    if (SUCCEEDED(hr)) {
        BYTE* pData = nullptr;
        hr = pBuffer->Lock(&pData, nullptr, nullptr);
        if (SUCCEEDED(hr)) {
            FillFrame(pData);
            pBuffer->Unlock();
            pBuffer->SetCurrentLength(kNv12Size);
        }
    }
    if (SUCCEEDED(hr)) {
        pSample->AddBuffer(pBuffer);
        LONGLONG duration = 10000000LL / kCamFps;
        // Windows Frame Server & Discord/WebRTC REQUIRE live MFGetSystemTime() timestamps!
        pSample->SetSampleTime(MFGetSystemTime());
        pSample->SetSampleDuration(duration);
        pSample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
        m_frameIndex++;
        if (pToken) {
            pSample->SetUnknown(MFSampleExtension_Token, pToken);
        }
        hr = m_pEventQueue->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, pSample);
    }

    if (pBuffer) pBuffer->Release();
    if (pSample) pSample->Release();
    return hr;
}

// ============================================================================
// OneControllSource Implementation
// ============================================================================
OneControllSource::OneControllSource() {
    g_dllRefCount++;
}

OneControllSource::~OneControllSource() {
    Shutdown();
    if (m_pStream) m_pStream->Release();
    if (m_pPD) m_pPD->Release();
    if (m_pSourceAttrs) m_pSourceAttrs->Release();
    if (m_pStreamAttrs) m_pStreamAttrs->Release();
    if (m_pEventQueue) m_pEventQueue->Release();
    g_dllRefCount--;
}

HRESULT OneControllSource::Initialize() {
    HRESULT hr = MFCreateEventQueue(&m_pEventQueue);
    if (FAILED(hr)) return hr;

    IMFMediaType* pType = nullptr;
    hr = CreateNv12MediaType(&pType);
    if (FAILED(hr)) return hr;

    IMFStreamDescriptor* pSD = nullptr;
    hr = MFCreateStreamDescriptor(0, 1, &pType, &pSD);
    if (SUCCEEDED(hr)) {
        IMFMediaTypeHandler* pHandler = nullptr;
        if (SUCCEEDED(pSD->GetMediaTypeHandler(&pHandler))) {
            pHandler->SetCurrentMediaType(pType);
            pHandler->Release();
        }
        pSD->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE);
        pSD->SetUINT32(MF_DEVICESTREAM_STREAM_ID, 0);
        pSD->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
        pSD->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);
    }
    pType->Release();
    if (FAILED(hr)) return hr;

    hr = MFCreatePresentationDescriptor(1, &pSD, &m_pPD);
    if (SUCCEEDED(hr)) {
        m_pPD->SelectStream(0);
        m_pStream = new OneControllStream(this, pSD);
    }

    MFCreateAttributes(&m_pSourceAttrs, 4);
    if (m_pSourceAttrs) {
        m_pSourceAttrs->SetUINT32(MF_VIRTUALCAMERA_PROVIDE_ASSOCIATED_CAMERA_SOURCES, 0);
    }
    MFCreateAttributes(&m_pStreamAttrs, 4);
    if (m_pStreamAttrs) {
        m_pStreamAttrs->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE);
        m_pStreamAttrs->SetUINT32(MF_DEVICESTREAM_STREAM_ID, 0);
        m_pStreamAttrs->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
        m_pStreamAttrs->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);
    }

    pSD->Release();
    return hr;
}

STDMETHODIMP OneControllSource::QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    if (riid == IID_IUnknown || riid == IID_IMFMediaEventGenerator ||
        riid == IID_IMFMediaSource || riid == IID_IMFMediaSourceEx) {
        *ppv = static_cast<IMFMediaSourceEx*>(this);
        AddRef();
        return S_OK;
    }
    if (riid == IID_IMFGetService) {
        *ppv = static_cast<IMFGetService*>(this);
        AddRef();
        return S_OK;
    }
    if (riid == __uuidof(IKsControl)) {
        *ppv = static_cast<IKsControl*>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) OneControllSource::AddRef() { return ++m_refCount; }
STDMETHODIMP_(ULONG) OneControllSource::Release() {
    ULONG c = --m_refCount;
    if (c == 0) delete this;
    return c;
}

STDMETHODIMP OneControllSource::GetEvent(DWORD dwFlags, IMFMediaEvent** ppEvent) {
    return m_pEventQueue ? m_pEventQueue->GetEvent(dwFlags, ppEvent) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllSource::BeginGetEvent(IMFAsyncCallback* pCallback, IUnknown* punkState) {
    return m_pEventQueue ? m_pEventQueue->BeginGetEvent(pCallback, punkState) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllSource::EndGetEvent(IMFAsyncResult* pResult, IMFMediaEvent** ppEvent) {
    return m_pEventQueue ? m_pEventQueue->EndGetEvent(pResult, ppEvent) : MF_E_SHUTDOWN;
}
STDMETHODIMP OneControllSource::QueueEvent(MediaEventType met, REFGUID guidExtendedType, HRESULT hrStatus, const PROPVARIANT* pvValue) {
    return m_pEventQueue ? m_pEventQueue->QueueEventParamVar(met, guidExtendedType, hrStatus, pvValue) : MF_E_SHUTDOWN;
}

STDMETHODIMP OneControllSource::GetCharacteristics(DWORD* pdwCharacteristics) {
    if (!pdwCharacteristics) return E_POINTER;
    *pdwCharacteristics = MFMEDIASOURCE_IS_LIVE;
    return S_OK;
}

STDMETHODIMP OneControllSource::CreatePresentationDescriptor(IMFPresentationDescriptor** ppPD) {
    if (!ppPD) return E_POINTER;
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown || !m_pPD) return MF_E_SHUTDOWN;
    return m_pPD->Clone(ppPD);
}

STDMETHODIMP OneControllSource::Start(IMFPresentationDescriptor* pPD, const GUID* pguidTimeFormat, const PROPVARIANT* pvarStartPosition) {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    HRESULT hr = m_pEventQueue->QueueEventParamUnk(MENewStream, GUID_NULL, S_OK, static_cast<IMFMediaStream*>(m_pStream));
    if (SUCCEEDED(hr)) {
        hr = m_pEventQueue->QueueEventParamVar(MESourceStarted, GUID_NULL, S_OK, pvarStartPosition);
    }
    if (SUCCEEDED(hr)) {
        hr = m_pStream->Start(pvarStartPosition);
    }
    return hr;
}

STDMETHODIMP OneControllSource::Stop() {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return MF_E_SHUTDOWN;
    if (m_pStream) m_pStream->Stop();
    return m_pEventQueue->QueueEventParamVar(MESourceStopped, GUID_NULL, S_OK, nullptr);
}

STDMETHODIMP OneControllSource::Pause() { return MF_E_INVALID_STATE_TRANSITION; }

STDMETHODIMP OneControllSource::Shutdown() {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_shutdown) return S_OK;
    m_shutdown = true;
    if (m_pStream) m_pStream->Shutdown();
    if (m_pEventQueue) m_pEventQueue->Shutdown();
    return S_OK;
}

STDMETHODIMP OneControllSource::GetSourceAttributes(IMFAttributes** ppAttributes) {
    if (!ppAttributes) return E_POINTER;
    *ppAttributes = m_pSourceAttrs;
    if (m_pSourceAttrs) m_pSourceAttrs->AddRef();
    return S_OK;
}

STDMETHODIMP OneControllSource::GetStreamAttributes(DWORD dwStreamIdentifier, IMFAttributes** ppAttributes) {
    if (!ppAttributes) return E_POINTER;
    if (dwStreamIdentifier != 0) return MF_E_INVALIDSTREAMNUMBER;
    *ppAttributes = m_pStreamAttrs;
    if (m_pStreamAttrs) m_pStreamAttrs->AddRef();
    return S_OK;
}

STDMETHODIMP OneControllSource::GetService(REFGUID, REFIID riid, LPVOID* ppvObject) {
    return QueryInterface(riid, ppvObject);
}

// ============================================================================
// IMFActivate wrapper (Frame Server activates our CLSID via IMFActivate)
// ============================================================================
class OneControllActivate : public IMFActivate {
public:
    OneControllActivate() {
        g_dllRefCount++;
        MFCreateAttributes(&m_pAttrs, 4);
    }
    ~OneControllActivate() {
        if (m_pAttrs) m_pAttrs->Release();
        g_dllRefCount--;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IMFAttributes || riid == IID_IMFActivate) {
            *ppv = static_cast<IMFActivate*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++m_refCount; }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG c = --m_refCount;
        if (c == 0) delete this;
        return c;
    }

    // IMFActivate
    STDMETHODIMP ActivateObject(REFIID riid, void** ppv) override {
        auto* src = new OneControllSource();
        HRESULT hr = src->Initialize();
        if (SUCCEEDED(hr)) hr = src->QueryInterface(riid, ppv);
        src->Release();
        return hr;
    }
    STDMETHODIMP ShutdownObject() override { return S_OK; }
    STDMETHODIMP DetachObject() override { return S_OK; }

    // IMFAttributes forwarding
    STDMETHODIMP GetItem(REFGUID g, PROPVARIANT* v) override { return m_pAttrs->GetItem(g, v); }
    STDMETHODIMP GetItemType(REFGUID g, MF_ATTRIBUTE_TYPE* t) override { return m_pAttrs->GetItemType(g, t); }
    STDMETHODIMP CompareItem(REFGUID g, REFPROPVARIANT v, BOOL* b) override { return m_pAttrs->CompareItem(g, v, b); }
    STDMETHODIMP Compare(IMFAttributes* a, MF_ATTRIBUTES_MATCH_TYPE t, BOOL* b) override { return m_pAttrs->Compare(a, t, b); }
    STDMETHODIMP GetUINT32(REFGUID g, UINT32* v) override { return m_pAttrs->GetUINT32(g, v); }
    STDMETHODIMP GetUINT64(REFGUID g, UINT64* v) override { return m_pAttrs->GetUINT64(g, v); }
    STDMETHODIMP GetDouble(REFGUID g, double* v) override { return m_pAttrs->GetDouble(g, v); }
    STDMETHODIMP GetGUID(REFGUID g, GUID* v) override { return m_pAttrs->GetGUID(g, v); }
    STDMETHODIMP GetStringLength(REFGUID g, UINT32* l) override { return m_pAttrs->GetStringLength(g, l); }
    STDMETHODIMP GetString(REFGUID g, LPWSTR s, UINT32 c, UINT32* l) override { return m_pAttrs->GetString(g, s, c, l); }
    STDMETHODIMP GetAllocatedString(REFGUID g, LPWSTR* s, UINT32* l) override { return m_pAttrs->GetAllocatedString(g, s, l); }
    STDMETHODIMP GetBlobSize(REFGUID g, UINT32* l) override { return m_pAttrs->GetBlobSize(g, l); }
    STDMETHODIMP GetBlob(REFGUID g, UINT8* b, UINT32 c, UINT32* l) override { return m_pAttrs->GetBlob(g, b, c, l); }
    STDMETHODIMP GetAllocatedBlob(REFGUID g, UINT8** b, UINT32* l) override { return m_pAttrs->GetAllocatedBlob(g, b, l); }
    STDMETHODIMP GetUnknown(REFGUID g, REFIID r, LPVOID* p) override { return m_pAttrs->GetUnknown(g, r, p); }
    STDMETHODIMP SetItem(REFGUID g, REFPROPVARIANT v) override { return m_pAttrs->SetItem(g, v); }
    STDMETHODIMP DeleteItem(REFGUID g) override { return m_pAttrs->DeleteItem(g); }
    STDMETHODIMP DeleteAllItems() override { return m_pAttrs->DeleteAllItems(); }
    STDMETHODIMP SetUINT32(REFGUID g, UINT32 v) override { return m_pAttrs->SetUINT32(g, v); }
    STDMETHODIMP SetUINT64(REFGUID g, UINT64 v) override { return m_pAttrs->SetUINT64(g, v); }
    STDMETHODIMP SetDouble(REFGUID g, double v) override { return m_pAttrs->SetDouble(g, v); }
    STDMETHODIMP SetGUID(REFGUID g, REFGUID v) override { return m_pAttrs->SetGUID(g, v); }
    STDMETHODIMP SetString(REFGUID g, LPCWSTR v) override { return m_pAttrs->SetString(g, v); }
    STDMETHODIMP SetBlob(REFGUID g, const UINT8* b, UINT32 c) override { return m_pAttrs->SetBlob(g, b, c); }
    STDMETHODIMP SetUnknown(REFGUID g, IUnknown* u) override { return m_pAttrs->SetUnknown(g, u); }
    STDMETHODIMP LockStore() override { return m_pAttrs->LockStore(); }
    STDMETHODIMP UnlockStore() override { return m_pAttrs->UnlockStore(); }
    STDMETHODIMP GetCount(UINT32* c) override { return m_pAttrs->GetCount(c); }
    STDMETHODIMP GetItemByIndex(UINT32 i, GUID* g, PROPVARIANT* v) override { return m_pAttrs->GetItemByIndex(i, g, v); }
    STDMETHODIMP CopyAllItems(IMFAttributes* d) override { return m_pAttrs->CopyAllItems(d); }

private:
    std::atomic<ULONG> m_refCount{1};
    IMFAttributes* m_pAttrs = nullptr;
};

// ============================================================================
// COM Class Factory & DLL Exports
// ============================================================================
class OneControllClassFactory : public IClassFactory {
public:
    OneControllClassFactory() { g_dllRefCount++; }
    ~OneControllClassFactory() { g_dllRefCount--; }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) {
            *ppv = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++m_refCount; }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG c = --m_refCount;
        if (c == 0) delete this;
        return c;
    }

    STDMETHODIMP CreateInstance(IUnknown* pUnkOuter, REFIID riid, void** ppv) override {
        if (pUnkOuter) return CLASS_E_NOAGGREGATION;
        auto* act = new OneControllActivate();
        HRESULT hr = act->QueryInterface(riid, ppv);
        act->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL fLock) override {
        if (fLock) g_dllRefCount++; else g_dllRefCount--;
        return S_OK;
    }

private:
    std::atomic<ULONG> m_refCount{1};
};

BOOL APIENTRY DllMain(HMODULE hModule, DWORD ul_reason_for_call, LPVOID) {
    if (ul_reason_for_call == DLL_PROCESS_ATTACH) {
        g_hModule = hModule;
        DisableThreadLibraryCalls(hModule);
    }
    return TRUE;
}

extern "C" HRESULT __stdcall DllCanUnloadNow() {
    return g_dllRefCount.load() == 0 ? S_OK : S_FALSE;
}

extern "C" HRESULT __stdcall DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv) {
    if (rclsid != CLSID_OneControllVCam) return CLASS_E_CLASSNOTAVAILABLE;
    auto* factory = new OneControllClassFactory();
    HRESULT hr = factory->QueryInterface(riid, ppv);
    factory->Release();
    return hr;
}

extern "C" HRESULT __stdcall DllRegisterServer() {
    wchar_t dllPath[MAX_PATH] = {};
    if (!GetModuleFileNameW(g_hModule, dllPath, MAX_PATH)) return E_FAIL;

    wchar_t keyPath[256];
    wsprintfW(keyPath, L"SOFTWARE\\Classes\\CLSID\\%s\\InprocServer32", kClsidStr);

    HKEY hKey = nullptr;
    if (RegCreateKeyExW(HKEY_LOCAL_MACHINE, keyPath, 0, nullptr, 0, KEY_WRITE, nullptr, &hKey, nullptr) != ERROR_SUCCESS) {
        return E_ACCESSDENIED;
    }
    RegSetValueExW(hKey, nullptr, 0, REG_SZ, (const BYTE*)dllPath, (DWORD)((wcslen(dllPath) + 1) * sizeof(wchar_t)));
    const wchar_t* model = L"Both";
    RegSetValueExW(hKey, L"ThreadingModel", 0, REG_SZ, (const BYTE*)model, (DWORD)((wcslen(model) + 1) * sizeof(wchar_t)));
    RegCloseKey(hKey);
    return S_OK;
}

extern "C" HRESULT __stdcall DllUnregisterServer() {
    wchar_t keyPath[256];
    wsprintfW(keyPath, L"SOFTWARE\\Classes\\CLSID\\%s", kClsidStr);
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, keyPath);
    return S_OK;
}
