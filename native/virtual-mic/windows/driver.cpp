// Two independent paths: feeder -> DAC -> line out, microphone -> ADC -> capture.
// Each adapter has its own Rust timeline. PortCls owns the subdevices.
#include <initguid.h>
#include "stream.h"

static KSDATARANGE_AUDIO pcm = {
    {sizeof(KSDATARANGE_AUDIO),0,0,0,STATICGUIDOF(KSDATAFORMAT_TYPE_AUDIO),
     STATICGUIDOF(KSDATAFORMAT_SUBTYPE_PCM),STATICGUIDOF(KSDATAFORMAT_SPECIFIER_WAVEFORMATEX)},
    2,16,16,48000,48000
};
static KSDATARANGE bridge = {
    sizeof(KSDATARANGE),0,0,0,STATICGUIDOF(KSDATAFORMAT_TYPE_AUDIO),
    STATICGUIDOF(KSDATAFORMAT_SUBTYPE_ANALOG),STATICGUIDOF(KSDATAFORMAT_SPECIFIER_NONE)
};
static PKSDATARANGE digital[]={&pcm.DataRange}, analog[]={&bridge};
static PCCONNECTION_DESCRIPTOR direct[]={{PCFILTER_NODE,0,PCFILTER_NODE,1}};
static PCCONNECTION_DESCRIPTOR convert[]={{PCFILTER_NODE,0,0,1},{0,0,PCFILTER_NODE,1}};

template<class Interface> class Filter : public Interface, public Resident {
    PCPIN_DESCRIPTOR pins[2]={};
    PCNODE_DESCRIPTOR node={};
    PCFILTER_DESCRIPTOR desc={};
protected:
    bool input;
public:
    Filter(bool capture, bool wave):input(capture) {
        for (int i=0;i<2;i++) {
            auto &p=pins[i];
            auto &k=p.KsPinDescriptor;
            bool stream=wave && i==int(capture);
            k.DataFlow=i ? KSPIN_DATAFLOW_OUT : KSPIN_DATAFLOW_IN;
            k.Communication=stream ? KSPIN_COMMUNICATION_SINK : KSPIN_COMMUNICATION_NONE;
            k.DataRangesCount=1;
            k.DataRanges=stream ? digital : analog;
            k.Category=&KSCATEGORY_AUDIO;
            if (!wave && i!=int(capture))
                k.Category=capture ? &KSNODETYPE_MICROPHONE : &KSNODETYPE_LINE_CONNECTOR;
            if (stream) p.MaxGlobalInstanceCount=p.MaxFilterInstanceCount=1;
        }
        node.Type=capture ? &KSNODETYPE_ADC : &KSNODETYPE_DAC;
        desc.PinSize=sizeof(*pins);
        desc.PinCount=2;
        desc.Pins=pins;
        desc.NodeSize=sizeof(node);
        desc.NodeCount=wave ? 1 : 0;
        desc.Nodes=wave ? &node : nullptr;
        desc.ConnectionCount=wave ? 2 : 1;
        desc.Connections=wave ? convert : direct;
    }
    STDMETHODIMP QueryInterface(REFIID id,PVOID *out) override {
        *out=nullptr;
        const GUID &kind=desc.NodeCount ? IID_IMiniportWaveRT : IID_IMiniportTopology;
        if (!IsEqualGUIDAligned(id,IID_IUnknown) && !IsEqualGUIDAligned(id,IID_IMiniport)
            && !IsEqualGUIDAligned(id,kind)) return STATUS_NOINTERFACE;
        *out=static_cast<Interface *>(this);
        AddRef();
        return STATUS_SUCCESS;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return retain(); }
    STDMETHODIMP GetDescription(PPCFILTER_DESCRIPTOR *out) override { *out=&desc; return STATUS_SUCCESS; }
    STDMETHODIMP DataRangeIntersection(ULONG pin, PKSDATARANGE request, PKSDATARANGE,
        ULONG capacity, PVOID data, PULONG needed) override {
        if (!desc.NodeCount || pin!=ULONG(input) || request->FormatSize<sizeof(KSDATARANGE_AUDIO))
            return STATUS_NOT_IMPLEMENTED;
        auto r=reinterpret_cast<PKSDATARANGE_AUDIO>(request);
        if (r->MaximumChannels<2 || r->MinimumBitsPerSample>16 || r->MaximumBitsPerSample<16 ||
            r->MinimumSampleFrequency>48000 || r->MaximumSampleFrequency<48000) return STATUS_NO_MATCH;
        *needed=sizeof(KSDATAFORMAT_WAVEFORMATEX);
        if (!capacity) return STATUS_BUFFER_OVERFLOW;
        if (capacity<*needed) return STATUS_BUFFER_TOO_SMALL;
        auto f=static_cast<PKSDATAFORMAT_WAVEFORMATEX>(data);
        RtlZeroMemory(f,*needed);
        f->DataFormat=pcm.DataRange;
        f->DataFormat.FormatSize=*needed;
        f->DataFormat.SampleSize=4;
        f->WaveFormatEx={WAVE_FORMAT_PCM,2,48000,192000,4,16,0};
        return STATUS_SUCCESS;
    }
};

class Topology final : public Filter<IMiniportTopology> {
public:
    explicit Topology(bool capture):Filter(capture,false) {}
    STDMETHODIMP_(ULONG) Release() override { return drop(this); }
    STDMETHODIMP Init(PUNKNOWN,PRESOURCELIST,PPORTTOPOLOGY) override { return STATUS_SUCCESS; }
};
class Wave final : public Filter<IMiniportWaveRT> {
    Adapter *bus;
public:
    Wave(bool capture,Adapter *a):Filter(capture,true),bus(a) { bus->retain(); }
    ~Wave() { bus->drop(bus); }
    STDMETHODIMP_(ULONG) Release() override { return drop(this); }
    STDMETHODIMP Init(PUNKNOWN,PRESOURCELIST,PPORTWAVERT) override { return STATUS_SUCCESS; }
    STDMETHODIMP GetDeviceDescription(PDEVICE_DESCRIPTION p) override {
        RtlZeroMemory(p,sizeof(*p));
        p->Version=DEVICE_DESCRIPTION_VERSION;
        p->Master=TRUE;
        p->ScatterGather=TRUE;
        p->Dma32BitAddresses=TRUE;
        p->InterfaceType=PCIBus;
        p->MaximumLength=192000;
        return STATUS_SUCCESS;
    }
    STDMETHODIMP NewStream(PMINIPORTWAVERTSTREAM *out,PPORTWAVERTSTREAM port,ULONG pin,
                           BOOLEAN capture,PKSDATAFORMAT f) override {
        *out=nullptr;
        if (pin!=ULONG(input) || !!capture!=input || !NT_SUCCESS(checkFormat(f))) return STATUS_NO_MATCH;
        auto stream=new Stream(bus,port,input);
        if (!stream) return STATUS_INSUFFICIENT_RESOURCES;
        if (!stream->ready()) { stream->Release(); return STATUS_INSUFFICIENT_RESOURCES; }
        *out=stream;
        return STATUS_SUCCESS;
    }
};

static NTSTATUS install(PDEVICE_OBJECT device,PIRP irp,PRESOURCELIST resources,REFCLSID cls,
    PUNKNOWN mini,PCWSTR name,PPORT *port) {
    if (!mini) return STATUS_INSUFFICIENT_RESOURCES;
    NTSTATUS status=PcNewPort(port,cls);
    if (NT_SUCCESS(status)) status=(*port)->Init(device,irp,mini,nullptr,resources);
    if (NT_SUCCESS(status)) status=PcRegisterSubdevice(device,const_cast<PWSTR>(name),*port);
    mini->Release();
    return status;
}
static NTSTATUS start(PDEVICE_OBJECT device,PIRP irp,PRESOURCELIST resources) {
    auto bus=new Adapter;
    if (!bus) return STATUS_INSUFFICIENT_RESOURCES;
    NTSTATUS status=STATUS_SUCCESS;
    for (int i=0;i<2 && NT_SUCCESS(status);i++) {
        PPORT topology=nullptr,wave=nullptr;
        bool input=i==1;
        status=install(device,irp,resources,CLSID_PortTopology,new Topology(input),
                       input ? L"TopologyMic" : L"TopologyFeed",&topology);
        if (NT_SUCCESS(status))
            status=install(device,irp,resources,CLSID_PortWaveRT,new Wave(input,bus),
                           input ? L"WaveMic" : L"WaveFeed",&wave);
        if (NT_SUCCESS(status))
            status=PcRegisterPhysicalConnection(device,input ? topology : wave,1,input ? wave : topology,0);
        if (wave) wave->Release();
        if (topology) topology->Release();
    }
    bus->drop(bus);
    return status;
}
static NTSTATUS addDevice(PDRIVER_OBJECT driver,PDEVICE_OBJECT pdo) {
    return PcAddAdapterDevice(driver,pdo,start,4,0);
}
extern "C" DRIVER_INITIALIZE DriverEntry;
extern "C" NTSTATUS DriverEntry(PDRIVER_OBJECT driver,PUNICODE_STRING path) {
    return PcInitializeAdapterDriver(driver,path,addDevice);
}
