// PortCls WaveRT ABI. Rust owns all PCM access and sample-time matching.
// All objects allocated here remain resident for callbacks at DISPATCH_LEVEL.
#pragma once
#include <portcls.h>
#include <ksmedia.h>
#include "../mic.h"

struct Resident {
    volatile LONG refs = 1;
    static void *operator new(size_t n) noexcept {
        return ExAllocatePool2(POOL_FLAG_NON_PAGED, n, 'cMLL');
    }
    static void operator delete(void *p) noexcept { ExFreePoolWithTag(p, 'cMLL'); }
    ULONG retain() { return InterlockedIncrement(&refs); }
    template<class T> ULONG drop(T *self) {
        LONG count=InterlockedDecrement(&refs);
        if (!count) delete self;
        return count;
    }
};
struct Adapter final : Resident {
    LLTimeline timeline;
};

inline NTSTATUS checkFormat(PKSDATAFORMAT f) {
    if (!f || f->FormatSize < sizeof(KSDATAFORMAT)+sizeof(WAVEFORMATEX) ||
        !IsEqualGUIDAligned(f->MajorFormat,KSDATAFORMAT_TYPE_AUDIO) ||
        !IsEqualGUIDAligned(f->SubFormat,KSDATAFORMAT_SUBTYPE_PCM) ||
        !IsEqualGUIDAligned(f->Specifier,KSDATAFORMAT_SPECIFIER_WAVEFORMATEX))
        return STATUS_NO_MATCH;
    auto w=&reinterpret_cast<PKSDATAFORMAT_WAVEFORMATEX>(f)->WaveFormatEx;
    if (w->wFormatTag==WAVE_FORMAT_EXTENSIBLE) {
        if (w->cbSize<22 || f->FormatSize<sizeof(KSDATAFORMAT)+sizeof(WAVEFORMATEXTENSIBLE))
            return STATUS_NO_MATCH;
        auto ext=reinterpret_cast<PWAVEFORMATEXTENSIBLE>(w);
        if (!IsEqualGUIDAligned(ext->SubFormat,KSDATAFORMAT_SUBTYPE_PCM) ||
            ext->Samples.wValidBitsPerSample!=16) return STATUS_NO_MATCH;
    } else if (w->wFormatTag!=WAVE_FORMAT_PCM) return STATUS_NO_MATCH;
    return w->nChannels==2 && w->nSamplesPerSec==48000 && w->wBitsPerSample==16 &&
        w->nBlockAlign==4 && w->nAvgBytesPerSec==192000 ? STATUS_SUCCESS : STATUS_NO_MATCH;
}

class Stream final : public IMiniportWaveRTStreamNotification, public Resident {
    Adapter *bus;
    PPORTWAVERTSTREAM port;
    const bool capture;
    KSPIN_LOCK guard;
    PEX_TIMER timer=nullptr;
    PMDL mdl=nullptr;
    uint32_t *pcm=nullptr;
    ULONG frames=0, cursor=0, interval=0;
    PKEVENT event=nullptr;
    ULONGLONG last=0;
    bool active=false;

    static ULONGLONG clockFrame() {
        ULONGLONG counter;
        return KeQueryInterruptTimePrecise(&counter)*6/1250;
    }
    void advance() {
        if (!active || !pcm) return;
        ULONGLONG now=clockFrame();
        if (now<=last) return;
        ULONGLONG delta=now-last;
        ll_advance(&bus->timeline,last,delta,cursor,frames,pcm,capture);
        bool signal=interval && (cursor+delta)/interval!=cursor/interval;
        cursor=static_cast<ULONG>((cursor+delta)%frames);
        last=now;
        if (signal && event) KeSetEvent(event,IO_NO_INCREMENT,FALSE);
    }
    static void tick(PEX_TIMER, PVOID context) {
        auto self=static_cast<Stream *>(context);
        KIRQL irql;
        KeAcquireSpinLock(&self->guard,&irql);
        self->advance();
        KeReleaseSpinLock(&self->guard,irql);
    }
public:
    Stream(Adapter *a, PPORTWAVERTSTREAM p, bool input):bus(a),port(p),capture(input) {
        bus->retain();
        port->AddRef();
        KeInitializeSpinLock(&guard);
        timer=ExAllocateTimer(tick,this,EX_TIMER_HIGH_RESOLUTION);
    }
    bool ready() const { return timer!=nullptr; }
    ~Stream() {
        if (timer) ExDeleteTimer(timer,TRUE,TRUE,nullptr);
        if (mdl) FreeAudioBuffer(mdl,frames*4);
        port->Release();
        bus->drop(bus);
    }
    STDMETHODIMP QueryInterface(REFIID id, PVOID *out) override {
        *out=nullptr;
        if (!IsEqualGUIDAligned(id,IID_IUnknown) &&
            !IsEqualGUIDAligned(id,IID_IMiniportWaveRTStream) &&
            !IsEqualGUIDAligned(id,IID_IMiniportWaveRTStreamNotification))
            return STATUS_NOINTERFACE;
        *out=static_cast<IMiniportWaveRTStreamNotification *>(this);
        AddRef();
        return STATUS_SUCCESS;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return retain(); }
    STDMETHODIMP_(ULONG) Release() override { return drop(this); }
    STDMETHODIMP SetFormat(PKSDATAFORMAT f) override { return checkFormat(f); }
    STDMETHODIMP SetState(KSSTATE state) override {
        KIRQL irql;
        KeAcquireSpinLock(&guard,&irql);
        if (state==KSSTATE_RUN && !active) {
            if (!pcm) { KeReleaseSpinLock(&guard,irql); return STATUS_INVALID_DEVICE_STATE; }
            last=clockFrame();
            active=true;
            ExSetTimer(timer,-10000,10000,nullptr);
        } else if (state!=KSSTATE_RUN) {
            active=false;
            ExCancelTimer(timer,nullptr);
            if (state==KSSTATE_STOP) cursor=0;
            if (!capture) ll_clear(&bus->timeline);
        }
        KeReleaseSpinLock(&guard,irql);
        return STATUS_SUCCESS;
    }
    STDMETHODIMP GetPosition(PKSAUDIO_POSITION p) override {
        KIRQL irql;
        KeAcquireSpinLock(&guard,&irql);
        advance();
        p->PlayOffset=p->WriteOffset=cursor*4;
        KeReleaseSpinLock(&guard,irql);
        return STATUS_SUCCESS;
    }
    STDMETHODIMP AllocateAudioBuffer(ULONG size, PMDL *out, ULONG *actual, ULONG *offset,
                                      MEMORY_CACHING_TYPE *cache) override {
        return AllocateBufferWithNotification(0,size,out,actual,offset,cache);
    }
    STDMETHODIMP AllocateBufferWithNotification(ULONG notifications, ULONG size, PMDL *out,
        ULONG *actual, ULONG *offset, MEMORY_CACHING_TYPE *cache) override {
        if (mdl || size<4 || size>192000 || size%4 || notifications>2 ||
            (notifications && (size/4)%notifications)) return STATUS_INVALID_PARAMETER;
        PHYSICAL_ADDRESS high;
        high.QuadPart=MAXLONGLONG;
        PMDL pages=port->AllocatePagesForMdl(high,size);
        if (!pages) return STATUS_INSUFFICIENT_RESOURCES;
        if (MmGetMdlByteCount(pages)<size) {
            port->FreePagesFromMdl(pages);
            return STATUS_INSUFFICIENT_RESOURCES;
        }
        auto data=static_cast<uint32_t *>(port->MapAllocatedPages(pages,MmCached));
        if (!data) { port->FreePagesFromMdl(pages); return STATUS_INSUFFICIENT_RESOURCES; }
        RtlZeroMemory(data,size);
        *out=mdl=pages;
        *actual=size;
        *offset=0;
        *cache=MmCached;
        frames=size/4;
        interval=notifications ? frames/notifications : 0;
        pcm=data;
        return STATUS_SUCCESS;
    }
    STDMETHODIMP_(void) FreeAudioBuffer(PMDL pages, ULONG) override {
        if (!pages || pages!=mdl) return;
        KIRQL irql;
        KeAcquireSpinLock(&guard,&irql);
        active=false;
        auto data=pcm;
        pcm=nullptr;
        mdl=nullptr;
        cursor=frames=interval=0;
        if (!capture) ll_clear(&bus->timeline);
        KeReleaseSpinLock(&guard,irql);
        port->UnmapAllocatedPages(data,pages);
        port->FreePagesFromMdl(pages);
    }
    STDMETHODIMP_(void) FreeBufferWithNotification(PMDL pages, ULONG size) override {
        FreeAudioBuffer(pages,size);
    }
    STDMETHODIMP RegisterNotificationEvent(PKEVENT e) override {
        KIRQL irql;
        KeAcquireSpinLock(&guard,&irql);
        NTSTATUS status=event ? STATUS_DEVICE_BUSY : STATUS_SUCCESS;
        if (!event) event=e;
        KeReleaseSpinLock(&guard,irql);
        return status;
    }
    STDMETHODIMP UnregisterNotificationEvent(PKEVENT e) override {
        KIRQL irql;
        KeAcquireSpinLock(&guard,&irql);
        if (event==e) event=nullptr;
        KeReleaseSpinLock(&guard,irql);
        return STATUS_SUCCESS;
    }
    STDMETHODIMP_(void) GetHWLatency(PKSRTAUDIO_HWLATENCY p) override {
        RtlZeroMemory(p,sizeof(*p));
        if (capture) p->CodecDelay=200000;
    }
    STDMETHODIMP GetPositionRegister(PKSRTAUDIO_HWREGISTER) override { return STATUS_NOT_SUPPORTED; }
    STDMETHODIMP GetClockRegister(PKSRTAUDIO_HWREGISTER) override { return STATUS_NOT_SUPPORTED; }
};
