// PhoneCam Video - a DirectShow virtual camera, DroidCam-style.
//
// Registers itself as a video capture device ("PhoneCam Video") that any
// Windows app (browsers, Zoom, Teams...) can pick from its camera list.
//
// Frames come from the PhoneCam Viewer via a session-local shared memory
// block ("Local\PhoneCamVC") written by the C# viewer:
//
//   struct ShmHeader {          // little-endian
//     uint32 magic;             // 'PCAM' = 0x4D414350
//     uint32 width;
//     uint32 height;
//     uint32 frameSize;         // width*height*4 (BGRA)
//     uint64 frameIndex;        // increments per published frame (offset 16)
//   };
//   followed by two frame slots of MAX_FRAME_BYTES each:
//     slot(i) at 64 + (i & 1) * MAX_FRAME_BYTES
//
// Writer publishes frame N by filling slot N&1, then storing frameIndex=N.
// Reader copies slot (frameIndex & 1) and re-checks the index afterwards;
// on change it retries, so torn frames are never delivered.
//
// Build: see build.bat (x64 + x86).

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <dshow.h>

#include <time.h>
#include <stdint.h>
#include <vector>

EXTERN_C IMAGE_DOS_HEADER __ImageBase;

// ---- GUIDs not in any import lib -------------------------------------------

// {8E1B4C77-6A2D-4F9B-8C3E-5D0A7B2F1E9C} - our filter class (unique)
static const GUID CLSID_PhoneCamFilter =
{ 0x8e1b4c77, 0x6a2d, 0x4f9b, { 0x8c, 0x3e, 0x5d, 0x0a, 0x7b, 0x2f, 0x1e, 0x9c } };

// PROPSETID_Pin (ks.h) - apps identify capture pins through this set.
// NOTE: PROPSETID_Pin is {9B00F101-9722-11CF-A33E-00A0C911E5C7}; it shares its
// Data1 with AMPROPSETID_Pin below but is a DIFFERENT set. OBS's
// libdshowcapture queries THIS one (KSPROPERTY_PIN_CATEGORY = 11).
static const GUID KSPROPSETID_Pin_ =
{ 0x9b00f101, 0x9722, 0x11cf, { 0xa3, 0x3e, 0x00, 0xa0, 0xc9, 0x11, 0xe5, 0xc7 } };

// KSPROPERTY_PIN_CATEGORY (ks.h enum position 11)
static const DWORD KSPROPERTY_PIN_CATEGORY_ = 11;

// AMPROPSETID_Pin (ksmedia/edevdef) - DirectShow apps query the pin category
// through THIS property set with AMPROPERTY_PIN_CATEGORY = 0 (ffmpeg included).
static const GUID AMPROPSETID_Pin_ =
{ 0x9b00f101, 0x1567, 0x11d1, { 0xb3, 0xf1, 0x00, 0xaa, 0x00, 0x37, 0x61, 0xc5 } };
static const DWORD AMPROPERTY_PIN_CATEGORY_ = 0;

// PINNAME_VIDEO_CAPTURE (ksmedia.h)
static const GUID PINNAME_VIDEO_CAPTURE_ =
{ 0xfb6c4281, 0x0353, 0x11d1, { 0x90, 0x5f, 0x00, 0x00, 0xc0, 0xcc, 0x16, 0xba } };

// IAMStreamConfigV4W (DirectShow 8+/V4W_NT) - the interface that carries
// GetStreamCaps/GetOutputSize on modern DirectShow. OBS's libdshowcapture
// looks it up by this IID before falling back to on-demand QueryInterface, so
// answering it is what lets its SetSize() path run.
static const GUID IID_IAMStreamConfigV4W_ =
{ 0x87b4ee20, 0x26f2, 0x4875, { 0x9b, 0x0b, 0x88, 0x03, 0x14, 0x5c, 0x2b, 0xf2 } };

// Minimal declaration of the V4W interface layout: IUnknown + GetFormat +
// GetStreamCaps (same slots as IAMStreamConfig) only; GetOutputSize/SetSize are
// reached by OBS through its own header, we just need QueryInterface to answer.
struct IAMStreamConfigV4W : public IUnknown
{
};

// kFriendlyName is what apps (Discord, OBS, Chrome) list in their camera menu.
// kShmName is the shared-memory contract with the C# app - it must stay
// exactly "Local\PhoneCamVC" or the viewer and the driver stop talking.
static const WCHAR kFriendlyName[] = L"TruePhoneCam Video";
static const WCHAR kShmName[] = L"Local\\PhoneCamVC";

#define SHM_MAGIC      0x4D414350u   // 'PCAM'
#define SHM_HEADER     64
#define MAX_W          1920
#define MAX_H          1152   // tolerates HAL1's 1920x1088 preview sizes
#define MAX_FRAME_BYTES (MAX_W * MAX_H * 4)
#define DEFAULT_FPS    30
#define FRAME_INTERVAL (10000000ll / DEFAULT_FPS)   // 100ns units

// OBS's FilterData blob (advertises a "vids" video stream). Copying it keeps
// us byte-identical to a filter that is known to work in every browser.
static const BYTE kFilterData[] = {
    0x02,0x00,0x00,0x00,0x00,0x00,0x20,0x00,0x01,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
    0x30,0x70,0x69,0x33,0x08,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x01,0x00,0x00,0x00,
    0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x30,0x74,0x79,0x33,0x00,0x00,0x00,0x00,
    0x38,0x00,0x00,0x00,0x48,0x00,0x00,0x00,0x76,0x69,0x64,0x73,0x00,0x00,0x10,0x00,
    0x80,0x00,0x00,0xAA,0x00,0x38,0x9B,0x71,0x4E,0x56,0x31,0x32,0x00,0x00,0x10,0x00,
    0x80,0x00,0x00,0xAA,0x00,0x38,0x9B,0x71
};

// ---- tiny COM helpers -------------------------------------------------------

static LONG g_dllRefCount = 0;

static inline void DllAddRef() { InterlockedIncrement(&g_dllRefCount); }
static inline void DllRelease() { InterlockedDecrement(&g_dllRefCount); }

// ---- forward decls ----------------------------------------------------------

class CPhoneCamFilter;
class CPhoneCamPin;

// ---- media type offers ------------------------------------------------------

// The phone streams 320x240 / 640x480 / 1280x720 at 15/24/30/60 fps. The
// converters scale the shared-memory frame to whatever size was negotiated,
// so every combination below is a valid output.
struct OutputFormat { LONG w; LONG h; bool rgb24; LONGLONG interval; };
static const LONGLONG kInterval30 = 10000000ll / 30;
static const LONGLONG kInterval60 = 10000000ll / 60;
// Order matters: OBS's DShow input (libdshowcapture) walks GetStreamCaps and
// picks the format with the lowest "distance" from the requested config.
// When the user adds the source with ResType="Device Default" (the default),
// OBS seeds its search with the FIRST format returned by EnumMediaTypes, so
// listing the high-resolution formats first means OBS picks 1280x720 (matching
// what the viewer publishes) instead of 320x240 by default. YUY2 is listed
// before RGB24 because OBS's GetFormatRating assigns YUY2 a lower score, so
// OBS prefers it when distances are otherwise equal.
static const OutputFormat kFormats[] =
{
    // 16:9 ONLY. The phone streams 1280x720; when 4:3 entries (640x480,
    // 320x240) were also listed, apps picked one and showed a squashed 4:3
    // preview whose centre is shifted, which reads as "camera on the wrong
    // side". Never advertise an aspect ratio the source cannot deliver.
    { 1280, 720,  false, kInterval30 },
    { 1280, 720,  false, kInterval60 },
    { 1280, 720,  true,  kInterval30 },
    { 1280, 720,  true,  kInterval60 },
    { 1920, 1080, false, kInterval30 },
    { 1920, 1080, false, kInterval60 },
    { 1920, 1080, true,  kInterval30 },
    { 1920, 1080, true,  kInterval60 },
};
static const int kFormatCount = (int)(sizeof(kFormats) / sizeof(kFormats[0]));

static HRESULT MakeMediaType(LONG w, LONG h, bool rgb24, LONGLONG interval, AM_MEDIA_TYPE* pmt)
{
    ZeroMemory(pmt, sizeof(AM_MEDIA_TYPE));
    pmt->majortype = MEDIATYPE_Video;
    pmt->formattype = FORMAT_VideoInfo;
    pmt->bFixedSizeSamples = TRUE;
    pmt->bTemporalCompression = FALSE;

    VIDEOINFOHEADER* vih = (VIDEOINFOHEADER*)CoTaskMemAlloc(sizeof(VIDEOINFOHEADER));
    if (!vih) return E_OUTOFMEMORY;
    ZeroMemory(vih, sizeof(VIDEOINFOHEADER));

    RECT rc = { 0, 0, w, h };
    vih->rcSource = rc;
    vih->rcTarget = rc;
    vih->dwBitRate = w * h * 3 * 8 * (LONG)(10000000ll / interval);
    vih->AvgTimePerFrame = interval;

    BITMAPINFOHEADER& bi = vih->bmiHeader;
    bi.biSize = sizeof(BITMAPINFOHEADER);
    bi.biWidth = w;
    bi.biHeight = h;
    bi.biPlanes = 1;

    if (!rgb24)
    {
        pmt->subtype = MEDIASUBTYPE_YUY2;
        bi.biBitCount = 16;
        bi.biCompression = MAKEFOURCC('Y', 'U', 'Y', '2');
        bi.biSizeImage = w * h * 2;
    }
    else
    {
        pmt->subtype = MEDIASUBTYPE_RGB24;
        bi.biBitCount = 24;
        bi.biCompression = BI_RGB;
        bi.biSizeImage = w * h * 3;
    }
    pmt->lSampleSize = bi.biSizeImage;
    pmt->cbFormat = sizeof(VIDEOINFOHEADER);
    pmt->pbFormat = (BYTE*)vih;
    return S_OK;
}

static void FreeMediaType(AM_MEDIA_TYPE* pmt)
{
    if (pmt->pbFormat) { CoTaskMemFree(pmt->pbFormat); pmt->pbFormat = nullptr; }
    if (pmt->pUnk) { pmt->pUnk->Release(); pmt->pUnk = nullptr; }
}

static HRESULT CopyMediaType(const AM_MEDIA_TYPE* src, AM_MEDIA_TYPE* dst)
{
    *dst = *src;
    if (src->cbFormat && src->pbFormat)
    {
        dst->pbFormat = (BYTE*)CoTaskMemAlloc(src->cbFormat);
        if (!dst->pbFormat) return E_OUTOFMEMORY;
        memcpy(dst->pbFormat, src->pbFormat, src->cbFormat);
    }
    if (dst->pUnk) dst->pUnk->AddRef();
    return S_OK;
}

// ---- shared memory reader ---------------------------------------------------

struct ShmHeader
{
    uint32_t magic;
    uint32_t width;
    uint32_t height;
    uint32_t frameSize;
    uint64_t frameIndex;
};

class ShmReader
{
    HANDLE m_map = nullptr;
    BYTE* m_base = nullptr;
    std::vector<uint8_t> m_last;   // last good frame
    uint32_t m_w = 0, m_h = 0;
    uint64_t m_frameIndex = 0;

public:
    ShmReader() = default;
    ShmReader(const ShmReader&) = delete;
    ShmReader& operator=(const ShmReader&) = delete;
    ~ShmReader() { Close(); }

    void Close()
    {
        if (m_base) { UnmapViewOfFile(m_base); m_base = nullptr; }
        if (m_map) { CloseHandle(m_map); m_map = nullptr; }
        m_last.clear();
        m_w = m_h = 0;
    }

    bool Open()
    {
        if (m_base) return true;
        HANDLE map = OpenFileMappingW(FILE_MAP_READ, FALSE, kShmName);
        if (!map) return false;
        BYTE* base = (BYTE*)MapViewOfFile(map, FILE_MAP_READ, 0, 0, SHM_HEADER + MAX_FRAME_BYTES * 2);
        if (!base) { CloseHandle(map); return false; }
        m_map = map;
        m_base = base;
        return true;
    }

    const std::vector<uint8_t>& LastFrame() const { return m_last; }
    uint32_t Width() const { return m_w; }
    uint32_t Height() const { return m_h; }
    uint64_t FrameIndex() const { return m_frameIndex; }

    // Reads the newest published frame; retries past writer races.
    bool ReadLatest()
    {
        if (!m_base && !Open()) return false;

        ShmHeader hdr;
        for (int retry = 0; retry < 8; retry++)
        {
            memcpy(&hdr, m_base, sizeof(hdr));
            if (hdr.magic != SHM_MAGIC || hdr.width == 0 || hdr.height == 0 ||
                hdr.width > MAX_W || hdr.height > MAX_H ||
                hdr.frameSize != (uint32_t)hdr.width * hdr.height * 4)
                return false;

            const BYTE* slot = m_base + SHM_HEADER + (hdr.frameIndex & 1) * MAX_FRAME_BYTES;
            uint64_t before = hdr.frameIndex;

            m_last.resize(hdr.frameSize);
            memcpy(m_last.data(), slot, hdr.frameSize);

            ShmHeader check;
            memcpy(&check, m_base, sizeof(check));
            if (check.frameIndex == before)
            {
                m_w = hdr.width;
                m_h = hdr.height;
                m_frameIndex = hdr.frameIndex;
                return true;
            }
            // Writer raced us - read again.
        }
        return false;
    }
};

// ---- enumerators (forward) --------------------------------------------------

class CEnumPins : public IEnumPins
{
    CPhoneCamFilter* m_filter;
    ULONG m_pos = 0;

public:
    explicit CEnumPins(CPhoneCamFilter* f) : m_filter(f) {}
    STDMETHODIMP QueryInterface(REFIID, void**) override;
    volatile LONG m_rc = 1;
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_rc); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = (ULONG)InterlockedDecrement(&m_rc); if (r == 0) delete this; return r; }
    STDMETHODIMP Next(ULONG, IPin**, ULONG*) override;
    STDMETHODIMP Skip(ULONG) override;
    STDMETHODIMP Reset() override;
    STDMETHODIMP Clone(IEnumPins**) override;
};

class CEnumMediaTypes : public IEnumMediaTypes
{
    ULONG m_pos = 0;

public:
    CEnumMediaTypes() = default;
    STDMETHODIMP QueryInterface(REFIID, void**) override;
    volatile LONG m_rc = 1;
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_rc); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = (ULONG)InterlockedDecrement(&m_rc); if (r == 0) delete this; return r; }
    STDMETHODIMP Next(ULONG, AM_MEDIA_TYPE**, ULONG*) override;
    STDMETHODIMP Skip(ULONG) override;
    STDMETHODIMP Reset() override;
    STDMETHODIMP Clone(IEnumMediaTypes**) override;
};

// ---- the output pin ---------------------------------------------------------

class CPhoneCamPin : public IPin, public IKsPropertySet, public IAMStreamConfig
{
    CPhoneCamFilter* m_filter;
    LONG m_negW = 1280;                   // negotiated / preferred size
    LONG m_negH = 720;
    LONGLONG m_negInterval = FRAME_INTERVAL;  // negotiated frame interval (100ns)
    bool m_rgb24 = false;                 // negotiated / preferred format
    bool m_connected = false;
    IPin* m_downstream = nullptr;
    IMemInputPin* m_memInput = nullptr;
    IMemAllocator* m_allocator = nullptr;
    AM_MEDIA_TYPE m_mt = {};
    bool m_mtValid = false;

    friend class CPhoneCamFilter;

public:
    explicit CPhoneCamPin(CPhoneCamFilter* f) : m_filter(f) {}
    ~CPhoneCamPin();

    bool IsConnected() const { return m_connected; }
    LONG NegotiatedWidth() const { return m_negW; }
    LONG NegotiatedHeight() const { return m_negH; }
    bool NegotiatedRgb24() const { return m_rgb24; }
    LONGLONG NegotiatedInterval() const { return m_negInterval; }

    // Called by the filter on state changes.
    HRESULT BeginDeliveryThread();
    void StopDeliveryThread();

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IPin) *ppv = (IPin*)this;
        else if (riid == IID_IKsPropertySet) *ppv = (IKsPropertySet*)this;
        else if (riid == IID_IAMStreamConfig) *ppv = (IAMStreamConfig*)this;
        else if (riid == IID_IAMStreamConfigV4W_) *ppv = (IAMStreamConfigV4W*)this;
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }
    volatile LONG m_rc = 1;
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_rc); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = (ULONG)InterlockedDecrement(&m_rc); if (r == 0) delete this; return r; }

    // ---- IPin ----
    STDMETHODIMP Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP ReceiveConnection(IPin* pConnector, const AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP Disconnect() override;
    STDMETHODIMP ConnectedTo(IPin** pPin) override;
    STDMETHODIMP ConnectionMediaType(AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP QueryPinInfo(PIN_INFO* pInfo) override;
    STDMETHODIMP QueryDirection(PIN_DIRECTION* pDir) override
    {
        if (!pDir) return E_POINTER;
        *pDir = PINDIR_OUTPUT;
        return S_OK;
    }
    STDMETHODIMP QueryId(LPWSTR* Id) override;
    STDMETHODIMP QueryAccept(const AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP EnumMediaTypes(IEnumMediaTypes** ppEnum) override
    {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new CEnumMediaTypes();
        return S_OK;
    }
    STDMETHODIMP QueryInternalConnections(IPin**, ULONG*) override { return E_NOTIMPL; }
    STDMETHODIMP EndOfStream() override { return S_OK; }
    STDMETHODIMP BeginFlush() override { return S_OK; }
    STDMETHODIMP EndFlush() override { return S_OK; }
    STDMETHODIMP NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) override { return S_OK; }

    // ---- IKsPropertySet ----
    STDMETHODIMP Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID, DWORD, LPVOID pPropData,
                     DWORD cbPropData, DWORD* pcbReturned) override;
    STDMETHODIMP Set(REFGUID, DWORD, LPVOID, DWORD, LPVOID, DWORD) override { return E_PROP_ID_UNSUPPORTED; }
    STDMETHODIMP QuerySupported(REFGUID guidPropSet, DWORD dwPropID, DWORD* pTypeSupport) override;

    // ---- IAMStreamConfig ----
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* pmt) override;
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** ppmt) override;
    STDMETHODIMP GetNumberOfCapabilities(int* piCount, int* piSize) override;
    STDMETHODIMP GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC) override;
    // IAMStreamConfigV4W layout (vtable slot 4, right after GetStreamCaps);
    // not declared in every SDK header, so deliberately not marked override.
    STDMETHODIMP GetOutputSize(LONG* pSize, LONG* prect, LONG* plane, LONG* bitcount);

    HRESULT CheckMediaType(const AM_MEDIA_TYPE* pmt);
};

// ---- the filter -------------------------------------------------------------

class CPhoneCamFilter : public IBaseFilter, public IAMFilterMiscFlags
{
    volatile LONG m_frc = 1;
    // BISECT-F2: plain refcount
    CRITICAL_SECTION m_cs;
    FILTER_STATE m_state = State_Stopped;
    IGraphBuilder* m_graph = nullptr;
    CPhoneCamPin* m_pin = nullptr;

    HANDLE m_thread = nullptr;
    volatile bool m_deliverRun = false;

    friend class CPhoneCamPin;

public:
    CPhoneCamFilter();
    ~CPhoneCamFilter();

    CPhoneCamPin* Pin() { return m_pin; }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IBaseFilter || riid == IID_IMediaFilter || riid == IID_IPersist)
            *ppv = (IBaseFilter*)this;
        else if (riid == IID_IAMFilterMiscFlags) *ppv = (IAMFilterMiscFlags*)this;
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_frc); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = (ULONG)InterlockedDecrement(&m_frc); if (r==0) delete this; return r; }

    // ---- IPersist ----
    STDMETHODIMP GetClassID(CLSID* pClassID) override
    {
        if (!pClassID) return E_POINTER;
        *pClassID = CLSID_PhoneCamFilter;
        return S_OK;
    }

    // ---- IMediaFilter / IBaseFilter ----
    STDMETHODIMP Stop() override;
    STDMETHODIMP Pause() override;
    STDMETHODIMP Run(REFERENCE_TIME tStart) override;
    STDMETHODIMP GetState(DWORD dwMilliSecsTimeout, FILTER_STATE* State) override;
    STDMETHODIMP SetSyncSource(IReferenceClock* pClock) override { return S_OK; }
    STDMETHODIMP GetSyncSource(IReferenceClock** pClock) override
    {
        if (!pClock) return E_POINTER;
        *pClock = nullptr;
        return S_OK;
    }
    STDMETHODIMP EnumPins(IEnumPins** ppEnum) override
    {
        if (!ppEnum) return E_POINTER;
        *ppEnum = new CEnumPins(this);
        return S_OK;
    }
    STDMETHODIMP FindPin(LPCWSTR Id, IPin** ppPin) override
    {
        if (!ppPin || !Id) return E_POINTER;
        if (wcscmp(Id, L"1") == 0) { *ppPin = m_pin; m_pin->AddRef(); return S_OK; }
        *ppPin = nullptr;
        return VFW_E_NOT_FOUND;
    }
    STDMETHODIMP QueryFilterInfo(FILTER_INFO* pInfo) override
    {
        if (!pInfo) return E_POINTER;
        wcscpy_s(pInfo->achName, kFriendlyName);
        pInfo->pGraph = m_graph;
        if (m_graph) m_graph->AddRef();
        return S_OK;
    }
    STDMETHODIMP JoinFilterGraph(IFilterGraph* pGraph, LPCWSTR pName) override
    {
        m_graph = (IGraphBuilder*)pGraph;   // no ref: DirectShow holds a circular ref by design
        return S_OK;
    }
    STDMETHODIMP QueryVendorInfo(LPWSTR* pVendorInfo) override { return E_NOTIMPL; }

    // ---- IAMFilterMiscFlags ----
    STDMETHODIMP_(ULONG) GetMiscFlags() override
    {
        return AM_FILTER_MISC_FLAGS_IS_SOURCE;
    }

private:
    static DWORD WINAPI DeliveryThreadStatic(LPVOID param);
    void DeliveryLoop();
};

// ---- pin implementation -----------------------------------------------------

CPhoneCamPin::~CPhoneCamPin()
{
    FreeMediaType(&m_mt);
    if (m_allocator) m_allocator->Release();
    if (m_memInput) m_memInput->Release();
    if (m_downstream) m_downstream->Release();
}

HRESULT CPhoneCamPin::CheckMediaType(const AM_MEDIA_TYPE* pmt)
{
    if (!pmt) return E_POINTER;
    if (pmt->majortype != MEDIATYPE_Video || pmt->formattype != FORMAT_VideoInfo || !pmt->pbFormat)
        return E_FAIL;
    const VIDEOINFOHEADER* vih = (const VIDEOINFOHEADER*)pmt->pbFormat;
    if (vih->bmiHeader.biWidth <= 0 || abs((int)vih->bmiHeader.biHeight) <= 0)
        return E_FAIL;

    // Accept exactly the sizes we advertise in GetStreamCaps.
    bool known = false;
    for (int i = 0; i < kFormatCount; ++i)
    {
        if (vih->bmiHeader.biWidth == kFormats[i].w &&
            abs((int)vih->bmiHeader.biHeight) == kFormats[i].h) { known = true; break; }
    }
    if (!known) return E_FAIL;

    if (pmt->subtype == MEDIASUBTYPE_YUY2 && vih->bmiHeader.biCompression == MAKEFOURCC('Y', 'U', 'Y', '2'))
        return S_OK;
    if (pmt->subtype == MEDIASUBTYPE_RGB24 && vih->bmiHeader.biCompression == BI_RGB)
        return S_OK;
    return E_FAIL;
}

STDMETHODIMP CPhoneCamPin::Connect(IPin* pReceivePin, const AM_MEDIA_TYPE* pmt)
{
    if (!pReceivePin) return E_POINTER;
    if (m_connected) return VFW_E_ALREADY_CONNECTED;
    if (m_filter->m_state != State_Stopped) return VFW_E_FILTER_ACTIVE;
    // pmt == nullptr means "any" - default to YUY2.
    AM_MEDIA_TYPE mt;
    HRESULT hr;
    bool wildcard = (!pmt || pmt->majortype == GUID_NULL ||
                     (pmt->subtype == GUID_NULL && pmt->formattype == GUID_NULL));
    if (!wildcard)
    {
        hr = CheckMediaType(pmt);
        if (FAILED(hr)) return hr;
        hr = CopyMediaType(pmt, &mt);
        if (FAILED(hr)) return hr;
    }
    else
    {
        bool wantRgb = (pmt && pmt->subtype == MEDIASUBTYPE_RGB24);
        hr = MakeMediaType(m_negW, m_negH, wantRgb, m_negInterval, &mt);
        if (FAILED(hr)) return hr;
    }

    hr = pReceivePin->ReceiveConnection(this, &mt);
    if (FAILED(hr)) { FreeMediaType(&mt); return hr; }

    // Negotiate the allocator with the downstream input pin.
    IMemInputPin* memInput = nullptr;
    hr = pReceivePin->QueryInterface(IID_IMemInputPin, (void**)&memInput);
    if (FAILED(hr)) { FreeMediaType(&mt); return hr; }

    IMemAllocator* alloc = nullptr;
    hr = memInput->GetAllocator(&alloc);
    if (FAILED(hr))
    {
        hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER,
                              IID_IMemAllocator, (void**)&alloc);
    }
    if (FAILED(hr)) { memInput->Release(); FreeMediaType(&mt); return hr; }

    const VIDEOINFOHEADER* vih = (const VIDEOINFOHEADER*)mt.pbFormat;
    ALLOCATOR_PROPERTIES props = {};
    props.cbBuffer = vih->bmiHeader.biSizeImage;
    props.cBuffers = 2;
    props.cbAlign = 4;
    props.cbPrefix = 0;
    ALLOCATOR_PROPERTIES actual;
    hr = alloc->SetProperties(&props, &actual);
    if (SUCCEEDED(hr))
        hr = memInput->NotifyAllocator(alloc, FALSE);
    if (FAILED(hr))
    {
        alloc->Release(); memInput->Release(); FreeMediaType(&mt);
        return hr;
    }

    m_downstream = pReceivePin;
    m_downstream->AddRef();
    m_memInput = memInput;
    m_allocator = alloc;
    FreeMediaType(&m_mt);
    m_mt = mt;
    m_mtValid = true;
    m_rgb24 = (mt.subtype == MEDIASUBTYPE_RGB24);
    {
        const VIDEOINFOHEADER* vneg = (const VIDEOINFOHEADER*)mt.pbFormat;
        if (vneg)
        {
            m_negW = vneg->bmiHeader.biWidth;
            m_negH = vneg->bmiHeader.biHeight;
            if (vneg->AvgTimePerFrame > 0)
                m_negInterval = vneg->AvgTimePerFrame;
        }
    }
    m_connected = true;
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::ReceiveConnection(IPin* pConnector, const AM_MEDIA_TYPE* pmt)
{
    if (!pConnector || !pmt) return E_POINTER;
    HRESULT hr = CheckMediaType(pmt);
    if (FAILED(hr)) return hr;
    if (m_downstream) m_downstream->Release();
    m_downstream = pConnector;
    m_downstream->AddRef();
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::Disconnect()
{
    if (m_filter->m_state != State_Stopped) return VFW_E_FILTER_ACTIVE;
    if (!m_connected) return VFW_E_NOT_CONNECTED;
    m_connected = false;
    m_mtValid = false;
    if (m_allocator) { m_allocator->Release(); m_allocator = nullptr; }
    if (m_memInput) { m_memInput->Release(); m_memInput = nullptr; }
    if (m_downstream) { m_downstream->Release(); m_downstream = nullptr; }
    FreeMediaType(&m_mt);
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::ConnectedTo(IPin** pPin)
{
    // Zero the out-param even on failure: qcap.dll's FindInterface (used by
    // OBS) dereferences the out-param WITHOUT checking the HRESULT, so an
    // untouched stack value here becomes a wild pointer (obs64.exe crash
    // when adding the camera).
    if (pPin) *pPin = nullptr;
    if (!pPin) return E_POINTER;
    if (!m_downstream) return VFW_E_NOT_CONNECTED;
    *pPin = m_downstream;
    m_downstream->AddRef();
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::ConnectionMediaType(AM_MEDIA_TYPE* pmt)
{
    if (!pmt) return E_POINTER;
    ZeroMemory(pmt, sizeof(AM_MEDIA_TYPE));   // defensive: some callers inspect on failure
    if (!m_mtValid) return VFW_E_NOT_CONNECTED;
    return CopyMediaType(&m_mt, pmt);
}

STDMETHODIMP CPhoneCamPin::QueryPinInfo(PIN_INFO* pInfo)
{
    if (!pInfo) return E_POINTER;
    pInfo->pFilter = m_filter;
    m_filter->AddRef();
    wcscpy_s(pInfo->achName, L"Video");
    pInfo->dir = PINDIR_OUTPUT;
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::QueryId(LPWSTR* Id)
{
    if (Id) *Id = nullptr;   // defensive zero-out on failure paths
    if (!Id) return E_POINTER;
    LPWSTR s = (LPWSTR)CoTaskMemAlloc(4 * sizeof(WCHAR));
    if (!s) return E_OUTOFMEMORY;
    wcscpy_s(s, 4, L"1");
    *Id = s;
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::QueryAccept(const AM_MEDIA_TYPE* pmt)
{
    return SUCCEEDED(CheckMediaType(pmt)) ? S_OK : S_FALSE;
}

// Apps identify capture pins through this property set.
STDMETHODIMP CPhoneCamPin::Get(REFGUID guidPropSet, DWORD dwPropID, LPVOID, DWORD,
                               LPVOID pPropData, DWORD cbPropData, DWORD* pcbReturned)
{
    if (!pPropData || cbPropData < sizeof(GUID))
        return E_POINTER;
    if (guidPropSet == AMPROPSETID_Pin_ && dwPropID == AMPROPERTY_PIN_CATEGORY_)
    {
        // What DirectShow clients query: libdshowcapture (OBS), ffmpeg, Graph
        // Edit. An unsupported ID here makes OBS reject the pin as a capture
        // pin even though it still lists the device as a video input.
        *(GUID*)pPropData = PINNAME_VIDEO_CAPTURE_;
        if (pcbReturned) *pcbReturned = sizeof(GUID);
        return S_OK;
    }
    if (guidPropSet == KSPROPSETID_Pin_ && dwPropID == KSPROPERTY_PIN_CATEGORY_)
    {
        *(GUID*)pPropData = PINNAME_VIDEO_CAPTURE_;
        if (pcbReturned) *pcbReturned = sizeof(GUID);
        return S_OK;
    }
    return (guidPropSet == KSPROPSETID_Pin_ || guidPropSet == AMPROPSETID_Pin_)
               ? E_PROP_ID_UNSUPPORTED : E_PROP_SET_UNSUPPORTED;
}

STDMETHODIMP CPhoneCamPin::QuerySupported(REFGUID guidPropSet, DWORD dwPropID, DWORD* pTypeSupport)
{
    bool known = (guidPropSet == AMPROPSETID_Pin_ && dwPropID == AMPROPERTY_PIN_CATEGORY_) ||
                 (guidPropSet == KSPROPSETID_Pin_ && dwPropID == KSPROPERTY_PIN_CATEGORY_);
    if (!known)
        return (guidPropSet == KSPROPSETID_Pin_ || guidPropSet == AMPROPSETID_Pin_)
                   ? E_PROP_ID_UNSUPPORTED : E_PROP_SET_UNSUPPORTED;
    if (pTypeSupport) *pTypeSupport = 1 /*KSPROPERTY_SUPPORT_GET*/;
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::SetFormat(AM_MEDIA_TYPE* pmt)
{
    if (!pmt) return E_POINTER;
    if (m_connected) return VFW_E_ALREADY_CONNECTED;
    HRESULT hr = CheckMediaType(pmt);
    if (FAILED(hr)) return hr;
    m_rgb24 = (pmt->subtype == MEDIASUBTYPE_RGB24);
    const VIDEOINFOHEADER* vih = (const VIDEOINFOHEADER*)pmt->pbFormat;
    if (vih)
    {
        m_negW = vih->bmiHeader.biWidth;
        m_negH = abs((int)vih->bmiHeader.biHeight);
        if (vih->AvgTimePerFrame > 0)
            m_negInterval = vih->AvgTimePerFrame;
    }
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::GetFormat(AM_MEDIA_TYPE** ppmt)
{
    if (ppmt) *ppmt = nullptr;   // defensive zero-out on failure paths
    if (!ppmt) return E_POINTER;
    AM_MEDIA_TYPE* pmt = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
    if (!pmt) return E_OUTOFMEMORY;
    HRESULT hr = MakeMediaType(m_negW, m_negH, m_rgb24, m_negInterval, pmt);
    if (FAILED(hr)) { CoTaskMemFree(pmt); return hr; }
    *ppmt = pmt;
    return S_OK;
}

// IAMStreamConfig::GetOutputSize (V4W_NT / DirectShow 8+): the configured
// frame size. OBS's libdshowcapture calls this first and, on success, uses
// the answer as the seed for its "closest format" search instead of the
// GetFormat() default - that is the difference between OBS activating
// 1280x720 and falling back to the smallest advertised size.
STDMETHODIMP CPhoneCamPin::GetOutputSize(LONG* pSize, LONG* prect, LONG* plane, LONG* bitcount)
{
    if (!pSize) return E_POINTER;
    pSize[0] = m_negW;
    pSize[1] = m_negH;
    if (prect) { prect[0] = 0; prect[1] = 0; prect[2] = m_negW; prect[3] = m_negH; }
    if (plane) *plane = 1;
    if (bitcount) *bitcount = m_rgb24 ? 24 : 16;
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::GetNumberOfCapabilities(int* piCount, int* piSize)
{
    if (!piCount || !piSize) return E_POINTER;
    *piCount = kFormatCount;
    *piSize = sizeof(VIDEO_STREAM_CONFIG_CAPS);
    return S_OK;
}

STDMETHODIMP CPhoneCamPin::GetStreamCaps(int iIndex, AM_MEDIA_TYPE** ppmt, BYTE* pSCC)
{
    if (ppmt) *ppmt = nullptr;   // defensive zero-out on failure paths
    if (iIndex < 0 || iIndex >= kFormatCount || !ppmt || !pSCC) return E_INVALIDARG;

    AM_MEDIA_TYPE* pmt = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
    if (!pmt) return E_OUTOFMEMORY;

    const OutputFormat& f = kFormats[iIndex];
    HRESULT hr = MakeMediaType(f.w, f.h, f.rgb24, f.interval, pmt);
    if (FAILED(hr)) { CoTaskMemFree(pmt); return hr; }
    *ppmt = pmt;

    VIDEO_STREAM_CONFIG_CAPS* caps = (VIDEO_STREAM_CONFIG_CAPS*)pSCC;
    ZeroMemory(caps, sizeof(VIDEO_STREAM_CONFIG_CAPS));
    caps->guid = pmt->subtype;
    caps->VideoStandard = 0;
    caps->InputSize.cx = f.w;
    caps->InputSize.cy = f.h;
    caps->MinCroppingSize.cx = f.w;
    caps->MinCroppingSize.cy = f.h;
    caps->MaxCroppingSize.cx = f.w;
    caps->MaxCroppingSize.cy = f.h;
    caps->MinOutputSize.cx = f.w;
    caps->MinOutputSize.cy = f.h;
    caps->MaxOutputSize.cx = f.w;
    caps->MaxOutputSize.cy = f.h;
    caps->MinFrameInterval = f.interval;
    caps->MaxFrameInterval = f.interval;
    caps->MaxBitsPerSecond = f.w * f.h * 3 * (LONG)(10000000ll / f.interval);
    return S_OK;
}

// ---- filter state / delivery ------------------------------------------------

STDMETHODIMP CPhoneCamFilter::Stop()
{
    EnterCriticalSection(&m_cs);
    m_state = State_Stopped;
    m_pin->StopDeliveryThread();
    if (m_pin && m_pin->m_allocator) m_pin->m_allocator->Decommit();
    LeaveCriticalSection(&m_cs);
    return S_OK;
}

STDMETHODIMP CPhoneCamFilter::Pause()
{
    EnterCriticalSection(&m_cs);
    m_state = State_Paused;
    if (m_pin && m_pin->m_allocator) m_pin->m_allocator->Commit();
    LeaveCriticalSection(&m_cs);
    return S_OK;
}

STDMETHODIMP CPhoneCamFilter::Run(REFERENCE_TIME tStart)
{
    (void)tStart;
    EnterCriticalSection(&m_cs);
    m_state = State_Running;
    m_pin->BeginDeliveryThread();
    LeaveCriticalSection(&m_cs);
    return S_OK;
}

STDMETHODIMP CPhoneCamFilter::GetState(DWORD, FILTER_STATE* State)
{
    if (!State) return E_POINTER;
    *State = m_state;
    return S_OK;
}

HRESULT CPhoneCamPin::BeginDeliveryThread()
{
    if (!m_connected || !m_memInput) return S_OK;      // nothing to feed yet
    if (m_filter->m_deliverRun) return S_OK;           // already running

    // NOTE: do NOT call NewSegment() on the downstream pin here.
    // Chromium's capture sink implements it as NOTREACHED() and the
    // video-capture service process dies the moment we call it.

    m_filter->m_deliverRun = true;
    m_filter->m_thread = CreateThread(nullptr, 0, CPhoneCamFilter::DeliveryThreadStatic, m_filter, 0, nullptr);
    return S_OK;
}

void CPhoneCamPin::StopDeliveryThread()
{
    CPhoneCamFilter* f = m_filter;
    f->m_deliverRun = false;

    // Decommit FIRST: if the delivery thread is blocked in GetBuffer
    // (allocator full because the consumer stopped draining frames),
    // decommit makes that call fail immediately instead of blocking
    // forever - the thread then exits within one loop iteration.
    if (m_allocator) m_allocator->Decommit();

    if (f->m_thread)
    {
        // The delivery loop normally exits within one frame (~33 ms).
        // If it is wedged (e.g. a sink that blocks in Receive), do NOT
        // close the handle and do NOT let the filter die under it: the
        // thread holds a filter reference of its own (see
        // DeliveryThreadStatic), so it stays safe until it finishes,
        // whenever that is.
        DWORD wr = WaitForSingleObject(f->m_thread, 2000);
        if (wr == WAIT_OBJECT_0)
            CloseHandle(f->m_thread);
        // On timeout the handle is intentionally leaked (a few bytes) -
        // closing it while the thread still runs would be undefined.
        f->m_thread = nullptr;
    }
}

DWORD WINAPI CPhoneCamFilter::DeliveryThreadStatic(LPVOID param)
{
    // Hold a reference for our own lifetime so Stop() can never free the
    // filter (and pin, allocator, downstream) underneath a wedged thread.
    CPhoneCamFilter* f = (CPhoneCamFilter*)param;
    f->AddRef();
    f->DeliveryLoop();
    f->Release();
    return 0;
}

// BGRA -> YUY2 (BT.601), the format every DirectShow consumer expects.
static inline BYTE Clamp255(int v)
{
    return (BYTE)(v < 0 ? 0 : (v > 255 ? 255 : v));
}

static void BgraToYuy2(const uint8_t* src, int sw, int sh, uint8_t* dst, int dw, int dh)
{
    const int dx = (sw << 16) / dw;
    const int dy = (sh << 16) / dh;
    // TOP-DOWN: buffer row 0 is the TOP of the picture.
    // Verified against a real Discord capture: apps render our buffer with
    // row 0 as the top edge. Writing bottom-up made the image upside down,
    // and an upside-down image also mirrors left/right - which is what made
    // the camera appear "on the opposite side" to the viewer. Both
    // conversion paths must agree.
    for (int y = 0; y < dh; y++)
    {
        const uint8_t* row = src + ((y * dy) >> 16) * sw * 4;
        uint8_t* out = dst + y * dw * 2;
        int sx = 0;
        for (int x = 0; x < dw; x += 2)
        {
            // dx is a fixed-point step (<<16); one output sample spans TWO
            // input columns, so the second must be sampled at sx + 2*dx.
            const uint8_t* p0 = row + (sx >> 16) * 4;
            const uint8_t* p1 = row + ((sx + 2 * dx) >> 16) * 4;
            int r0 = p0[2], g0 = p0[1], b0 = p0[0];
            int r1 = p1[2], g1 = p1[1], b1 = p1[0];
            int y0 = ((66 * r0 + 129 * g0 + 25 * b0 + 128) >> 8) + 16;
            int y1 = ((66 * r1 + 129 * g1 + 25 * b1 + 128) >> 8) + 16;
            int u = ((-38 * r0 - 74 * g0 + 112 * b0 + 128) >> 8) + 128;
            int v = ((112 * r0 - 94 * g0 - 18 * b0 + 128) >> 8) + 128;
            out[0] = Clamp255(y0);
            out[1] = Clamp255(u);
            out[2] = Clamp255(y1);
            out[3] = Clamp255(v);
            out += 4;
            sx += dx * 2;
        }
    }
}

static void BgraToRgb24(const uint8_t* src, int sw, int sh, uint8_t* dst, int dw, int dh)
{
    const int dx = (sw << 16) / dw;
    const int dy = (sh << 16) / dh;
    const int rowBytes = dw * 3;
    for (int y = 0; y < dh; y++)
    {
        const uint8_t* row = src + ((y * dy) >> 16) * sw * 4;
        // TOP-DOWN, same as the YUY2 path: buffer row 0 is the TOP of the
        // picture. Writing bottom-up made Discord show the frame upside down
        // (and therefore left/right swapped) while the viewer looked right.
        uint8_t* out = dst + y * rowBytes;
        int sx = 0;
        for (int x = 0; x < dw; x++)
        {
            const uint8_t* p = row + (sx >> 16) * 4;
            out[0] = p[0];
            out[1] = p[1];
            out[2] = p[2];
            out += 3;
            sx += dx;
        }
    }
}

void CPhoneCamFilter::DeliveryLoop()
{
    ShmReader shm;
    IMediaSample* sample = nullptr;
    DWORD startMs = 0;
    LONGLONG frameNo = 0;
    uint64_t lastSeenFrame = 0;
    bool haveLastFrame = false;
    uint64_t lastConvertedShm = UINT64_MAX;   // shm frameIndex already in sample
    int lastBw = 0, lastBh = 0; bool lastRgb = false;
    std::vector<uint8_t> lastConverted;       // cached converted frame

    // Pace by the NEGOTIATED frame interval (30 or 60 fps), and deliver
    // early whenever the phone publishes a fresh frame.
    const DWORD intervalMs = (DWORD)(m_pin->NegotiatedInterval() / 10000);

    while (m_deliverRun)
    {
        if (!m_pin->IsConnected() || !m_pin->m_allocator || !m_pin->m_memInput)
            break;

        DWORD now = timeGetTime();
        if (frameNo == 0) { startMs = now; }
        DWORD due = startMs + (DWORD)((frameNo * intervalMs) >> 0);
        if (now > due + 200) startMs += (now - due);   // fell behind, resync

        // Wait until due, but cut the wait short the moment a NEW phone
        // frame shows up (so 60 fps streams flow at 60 fps even though we
        // also deliver black at the negotiated rate when idle).
        shm.ReadLatest();
        while (m_deliverRun)
        {
            now = timeGetTime();
            LONG wait = (LONG)due - (LONG)now;
            if (wait <= 1) break;
            uint64_t cur = shm.FrameIndex();
            if (haveLastFrame && cur != lastSeenFrame) break;   // fresh frame
            Sleep(wait < 6 ? wait : 5);
            shm.ReadLatest();
        }
        if (!m_deliverRun) break;

        haveLastFrame = shm.ReadLatest();
        lastSeenFrame = shm.FrameIndex();

        int bw = (int)m_pin->NegotiatedWidth(), bh = (int)m_pin->NegotiatedHeight();
        bool rgb24 = m_pin->NegotiatedRgb24();

        HRESULT hr = m_pin->m_allocator->GetBuffer(&sample, nullptr, nullptr, 0);
        if (FAILED(hr) || !sample)
        {
            // Allocator decommitted (graph stopped) or otherwise failed:
            // stop delivering immediately. Never touch the sample.
            sample = nullptr;
            break;
        }

        BYTE* buf = nullptr;
        if (FAILED(sample->GetPointer(&buf)) || !buf)
        {
            sample->Release();
            sample = nullptr;
            break;
        }

        if (shm.LastFrame().empty() || shm.Width() == 0)
        {
            // Viewer not running (yet): deliver black, the camera is "live".
            size_t n = (size_t)(bw * bh * (rgb24 ? 3 : 2));
            memset(buf, 0, n);
            if (rgb24) { for (size_t i = 2; i < n; i += 3) buf[i] = 0; }  // pure black BGR
            else { for (size_t i = 0; i < n; i += 2) { buf[i] = 16; buf[i + 1] = 128; } }  // Y=16, C=128
            lastConvertedShm = UINT64_MAX;
        }
        else
        {
            // Convert ONCE per phone frame (not per delivery tick): the
            // consumer may pull the same SHM frame many times at 60 fps and
            // the CPU cost of re-converting is pure waste. Cache the result.
            const uint64_t curIdx = shm.FrameIndex();
            if (curIdx == lastConvertedShm && bw == lastBw && bh == lastBh && rgb24 == lastRgb)
            {
                memcpy(buf, lastConverted.data(), lastConverted.size());
            }
            else
            {
                const std::vector<uint8_t>& f = shm.LastFrame();
                if (rgb24)
                    BgraToRgb24(f.data(), (int)shm.Width(), (int)shm.Height(), buf, bw, bh);
                else
                    BgraToYuy2(f.data(), (int)shm.Width(), (int)shm.Height(), buf, bw, bh);

                // Remember the conversion (only for the consumer's buffer size).
                size_t outBytes = (size_t)bw * bh * (rgb24 ? 3 : 2);
                lastConverted.assign(buf, buf + outBytes);
                lastConvertedShm = curIdx;
                lastBw = bw; lastBh = bh; lastRgb = rgb24;
            }
        }

        // Stream time counts from 0 when the graph runs.
        LONGLONG rtStart = (LONGLONG)frameNo * m_pin->NegotiatedInterval();
        LONGLONG rtStop = rtStart + m_pin->NegotiatedInterval();
        sample->SetTime(&rtStart, &rtStop);
        sample->SetSyncPoint(TRUE);
        sample->SetDiscontinuity(FALSE);
        sample->SetActualDataLength(rgb24 ? bw * bh * 3 : bw * bh * 2);

        if (!m_deliverRun)
        {
            // Stop() arrived while we were filling this sample: bail out
            // instead of pushing one last frame into a tearing-down graph.
            sample->Release();
            sample = nullptr;
            break;
        }

        hr = m_pin->m_memInput->Receive(sample);
        sample->Release();
        sample = nullptr;
        frameNo++;
    }

    if (sample) sample->Release();
}

// ---- enumerator bodies ------------------------------------------------------

STDMETHODIMP CEnumPins::QueryInterface(REFIID riid, void** ppv)
{
    if (!ppv) return E_POINTER;
    if (riid == IID_IUnknown || riid == IID_IEnumPins) *ppv = (IEnumPins*)this;
    else { *ppv = nullptr; return E_NOINTERFACE; }
    AddRef();
    return S_OK;
}

STDMETHODIMP CEnumPins::Next(ULONG cPins, IPin** ppPins, ULONG* pcFetched)
{
    if (!ppPins || (cPins > 1 && !pcFetched)) return E_POINTER;
    ULONG fetched = 0;
    while (fetched < cPins && m_pos < 1)
    {
        ppPins[fetched] = m_filter->Pin();
        ppPins[fetched]->AddRef();
        fetched++;
        m_pos++;
    }
    if (fetched < cPins && ppPins) for (ULONG i = fetched; i < cPins; i++) ppPins[i] = nullptr;
    if (pcFetched) *pcFetched = fetched;
    return fetched == cPins ? S_OK : S_FALSE;
}

STDMETHODIMP CEnumPins::Skip(ULONG cPins)
{
    m_pos += cPins;
    return m_pos < 1 ? S_OK : S_FALSE;
}

STDMETHODIMP CEnumPins::Reset()
{
    m_pos = 0;
    return S_OK;
}

STDMETHODIMP CEnumPins::Clone(IEnumPins** ppEnum)
{
    if (!ppEnum) return E_POINTER;
    CEnumPins* e = new CEnumPins(m_filter);
    e->m_pos = m_pos;
    *ppEnum = e;
    return S_OK;
}

STDMETHODIMP CEnumMediaTypes::QueryInterface(REFIID riid, void** ppv)
{
    if (!ppv) return E_POINTER;
    if (riid == IID_IUnknown || riid == IID_IEnumMediaTypes) *ppv = (IEnumMediaTypes*)this;
    else { *ppv = nullptr; return E_NOINTERFACE; }
    AddRef();
    return S_OK;
}

STDMETHODIMP CEnumMediaTypes::Next(ULONG cTypes, AM_MEDIA_TYPE** ppTypes, ULONG* pcFetched)
{
    if (!ppTypes || (cTypes > 1 && !pcFetched)) return E_POINTER;
    ULONG fetched = 0;
    while (fetched < cTypes && m_pos < (ULONG)kFormatCount)
    {
        ppTypes[fetched] = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
        MakeMediaType(kFormats[m_pos].w, kFormats[m_pos].h, kFormats[m_pos].rgb24, kFormats[m_pos].interval, ppTypes[fetched]);
        fetched++;
        m_pos++;
    }
    if (fetched < cTypes && ppTypes) for (ULONG i = fetched; i < cTypes; i++) ppTypes[i] = nullptr;
    if (pcFetched) *pcFetched = fetched;
    return fetched == cTypes ? S_OK : S_FALSE;
}

STDMETHODIMP CEnumMediaTypes::Skip(ULONG cTypes)
{
    m_pos += cTypes;
    return m_pos < (ULONG)kFormatCount ? S_OK : S_FALSE;
}

STDMETHODIMP CEnumMediaTypes::Reset()
{
    m_pos = 0;
    return S_OK;
}

STDMETHODIMP CEnumMediaTypes::Clone(IEnumMediaTypes** ppEnum)
{
    if (!ppEnum) return E_POINTER;
    CEnumMediaTypes* e = new CEnumMediaTypes();
    e->m_pos = m_pos;
    *ppEnum = e;
    return S_OK;
}

// ---- filter construction ----------------------------------------------------

CPhoneCamFilter::CPhoneCamFilter()
{
    InitializeCriticalSectionAndSpinCount(&m_cs, 32);
    m_pin = new CPhoneCamPin(this);
    DllAddRef();
}

CPhoneCamFilter::~CPhoneCamFilter()
{
    m_pin->StopDeliveryThread();
    m_pin->Release();
    DeleteCriticalSection(&m_cs);
    DllRelease();
}

// ---- class factory ----------------------------------------------------------

class CPhoneCamFactory : public IClassFactory
{
public:
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) *ppv = (IClassFactory*)this;
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }
    volatile LONG m_rc = 1;
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_rc); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = (ULONG)InterlockedDecrement(&m_rc); if (r == 0) delete this; return r; }
    STDMETHODIMP CreateInstance(IUnknown* pOuter, REFIID riid, void** ppv) override
    {
        if (!ppv) return E_POINTER;
        if (pOuter) return CLASS_E_NOAGGREGATION;
        CPhoneCamFilter* f = new CPhoneCamFilter();
        HRESULT hr = f->QueryInterface(riid, ppv);
        f->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL) override { return S_OK; }
};

// ---- DLL exports ------------------------------------------------------------

STDAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, void** ppv)
{
    if (!ppv) return E_POINTER;
    if (rclsid != CLSID_PhoneCamFilter) return CLASS_E_CLASSNOTAVAILABLE;
    CPhoneCamFactory* f = new CPhoneCamFactory();
    HRESULT hr = f->QueryInterface(riid, ppv);
    f->Release();
    return hr;
}

STDAPI DllCanUnloadNow()
{
    return g_dllRefCount == 0 ? S_OK : S_FALSE;
}

static HRESULT WriteReg(HKEY root, const WCHAR* path, const WCHAR* valueName, DWORD type,
                        const BYTE* data, DWORD cbData)
{
    HKEY key;
    LONG r = RegCreateKeyExW(root, path, 0, nullptr, REG_OPTION_NON_VOLATILE, KEY_WRITE, nullptr, &key, nullptr);
    if (r != ERROR_SUCCESS) return HRESULT_FROM_WIN32(r);
    r = RegSetValueExW(key, valueName, 0, type, data, cbData);
    RegCloseKey(key);
    return HRESULT_FROM_WIN32(r);
}

// Registration is split HKLM-first (admin, what regsvr32 normally gets),
// falling back to HKCU (works without elevation - DirectShow merges both).
static HRESULT RegisterAt(HKEY root, const WCHAR* dllPath, const WCHAR* clsidStr)
{
    WCHAR path[256];

    swprintf_s(path, 256, L"Software\\Classes\\CLSID\\%s\\InprocServer32", clsidStr);
    HRESULT hr = WriteReg(root, path, nullptr, REG_SZ, (const BYTE*)dllPath,
                          (DWORD)((wcslen(dllPath) + 1) * sizeof(WCHAR)));
    if (FAILED(hr)) return hr;
    hr = WriteReg(root, path, L"ThreadingModel", REG_SZ, (const BYTE*)L"Both", 10 * sizeof(WCHAR));
    if (FAILED(hr)) return hr;

    // Device-category instance: this is what makes us enumerate as a camera.
    swprintf_s(path, 256,
        L"Software\\Classes\\CLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\%s", clsidStr);
    hr = WriteReg(root, path, L"FriendlyName", REG_SZ, (const BYTE*)kFriendlyName,
                  (DWORD)((wcslen(kFriendlyName) + 1) * sizeof(WCHAR)));
    if (FAILED(hr)) return hr;
    hr = WriteReg(root, path, L"CLSID", REG_SZ, (const BYTE*)clsidStr,
                  (DWORD)((wcslen(clsidStr) + 1) * sizeof(WCHAR)));
    if (FAILED(hr)) return hr;
    hr = WriteReg(root, path, L"FilterData", REG_BINARY, kFilterData, sizeof(kFilterData));
    return hr;
}

STDAPI DllRegisterServer()
{
    WCHAR dllPath[MAX_PATH];
    GetModuleFileNameW((HINSTANCE)&__ImageBase, dllPath, MAX_PATH);
    WCHAR clsidStr[64];
    StringFromGUID2(CLSID_PhoneCamFilter, clsidStr, 64);

    // Try the machine hive first; fall back to the user hive so a plain
    // (non-elevated) regsvr32 still works.
    HRESULT hr = RegisterAt(HKEY_LOCAL_MACHINE, dllPath, clsidStr);
    if (FAILED(hr))
        hr = RegisterAt(HKEY_CURRENT_USER, dllPath, clsidStr);
    return hr;
}

STDAPI DllUnregisterServer()
{
    WCHAR clsidStr[64];
    StringFromGUID2(CLSID_PhoneCamFilter, clsidStr, 64);
    WCHAR path[256];

    swprintf_s(path, 256, L"Software\\Classes\\CLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\%s", clsidStr);
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, path);
    RegDeleteTreeW(HKEY_CURRENT_USER, path);

    swprintf_s(path, 256, L"Software\\Classes\\CLSID\\%s", clsidStr);
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, path);
    RegDeleteTreeW(HKEY_CURRENT_USER, path);

    return S_OK;
}

