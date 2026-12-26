// Optional isolated H.264 DXVA2 decoder. Only shared D3D9Ex texture handles cross stdout.
// The WPF reader owns a slot until its next back buffer has been attached.
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d9.h>
#include <dxva2api.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <codecapi.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>
#include <stdint.h>
#include <stdio.h>
using Microsoft::WRL::ComPtr;
#pragma comment(lib,"d3d9")
#pragma comment(lib,"dxva2")
#pragma comment(lib,"mfplat")
#pragma comment(lib,"mfuuid")
#pragma comment(lib,"wmcodecdspuuid")
#pragma comment(lib,"ole32")
#pragma comment(lib,"evr")
#pragma comment(lib,"strmiids")
#pragma comment(lib,"mf")
#define CHECK(call) do { HRESULT hr_=(call); if(FAILED(hr_)){fprintf(stderr,"DXVA line %d: %08lx\n",__LINE__,hr_);return __LINE__;} } while(0)

static bool readAll(void *dst, DWORD size) {
    while(size) {
        DWORD n=0;
        if(!ReadFile(GetStdHandle(STD_INPUT_HANDLE),dst,size,&n,nullptr)||!n)return false;
        dst=static_cast<BYTE*>(dst)+n;
        size-=n;
    }
    return true;
}

struct Slot {
    HANDLE available=nullptr, shared=nullptr;
    ComPtr<IDirect3DTexture9> texture;
    ComPtr<IDirect3DSurface9> surface;
    ~Slot(){ if(available) CloseHandle(available); }
};

static HRESULT outputFormat(IMFTransform* decoder, UINT w, UINT h) {
    for(DWORD i=0;i<64;++i) {
        ComPtr<IMFMediaType> type;
        HRESULT hr=decoder->GetOutputAvailableType(0,i,&type);
        if(FAILED(hr))return hr;
        GUID subtype={};
        UINT width=0,height=0;
        // Decoders can expose macroblock padding (e.g. 1088 for a 1080-line desktop).
        if(SUCCEEDED(type->GetGUID(MF_MT_SUBTYPE,&subtype)) && subtype==MFVideoFormat_NV12 &&
           SUCCEEDED(MFGetAttributeSize(type.Get(),MF_MT_FRAME_SIZE,&width,&height)) &&
           width>=w && width-w<16 && height>=h && height-h<16) return decoder->SetOutputType(0,type.Get(),0);
    }
    return MF_E_INVALIDMEDIATYPE;
}

static int stream(const char* id,UINT w,UINT h) {
    ComPtr<IDirect3D9Ex> api;
    CHECK(Direct3DCreate9Ex(D3D_SDK_VERSION,&api));
    D3DPRESENT_PARAMETERS pp={};
    pp.BackBufferWidth=pp.BackBufferHeight=1;
    pp.SwapEffect=D3DSWAPEFFECT_DISCARD;
    pp.Windowed=TRUE;
    pp.hDeviceWindow=GetDesktopWindow();
    pp.PresentationInterval=D3DPRESENT_INTERVAL_IMMEDIATE;
    ComPtr<IDirect3DDevice9Ex> device;
    CHECK(api->CreateDeviceEx(0,D3DDEVTYPE_HAL,pp.hDeviceWindow,
        D3DCREATE_MULTITHREADED|D3DCREATE_FPU_PRESERVE|D3DCREATE_HARDWARE_VERTEXPROCESSING,
        &pp,nullptr,&device));
    UINT token=0;
    ComPtr<IDirect3DDeviceManager9> manager;
    CHECK(DXVA2CreateDirect3DDeviceManager9(&token,&manager));
    CHECK(manager->ResetDevice(device.Get(),token));
    ComPtr<IMFTransform> decoder;
    CHECK(CoCreateInstance(CLSID_CMSH264DecoderMFT,nullptr,CLSCTX_INPROC_SERVER,IID_PPV_ARGS(&decoder)));
    ComPtr<IMFAttributes> attrs;
    CHECK(decoder->GetAttributes(&attrs));
    CHECK(attrs->SetUINT32(MF_LOW_LATENCY,TRUE));
    ComPtr<ICodecAPI> codec;
    if(SUCCEEDED(decoder.As(&codec))) {
        VARIANT v={};
        v.vt=VT_BOOL; v.boolVal=VARIANT_TRUE;
        codec->SetValue(&CODECAPI_AVLowLatencyMode,&v);
    }
    CHECK(decoder->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,(ULONG_PTR)manager.Get()));
    ComPtr<IMFMediaType> input;
    CHECK(MFCreateMediaType(&input));
    CHECK(input->SetGUID(MF_MT_MAJOR_TYPE,MFMediaType_Video));
    CHECK(input->SetGUID(MF_MT_SUBTYPE,MFVideoFormat_H264));
    CHECK(MFSetAttributeSize(input.Get(),MF_MT_FRAME_SIZE,w,h));
    CHECK(input->SetUINT32(MF_MT_INTERLACE_MODE,MFVideoInterlace_Progressive));
    CHECK(decoder->SetInputType(0,input.Get(),0));
    CHECK(outputFormat(decoder.Get(),w,h));
    CHECK(decoder->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING,0));
    CHECK(decoder->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM,0));
    Slot slots[4];
    HANDLE waits[4];
    for(int i=0;i<4;++i) {
        auto& slot=slots[i];
        char name[80];
        sprintf_s(name,"Local\\LanLinkDecode-%s-%d",id,i);
        waits[i]=slot.available=OpenSemaphoreA(SYNCHRONIZE,FALSE,name);
        if(!waits[i])return __LINE__;
        CHECK(device->CreateTexture(w,h,1,D3DUSAGE_RENDERTARGET,D3DFMT_X8R8G8B8,D3DPOOL_DEFAULT,
            &slot.texture,&slot.shared));
        CHECK(slot.texture->GetSurfaceLevel(0,&slot.surface));
    }
    ComPtr<IDirect3DQuery9> fence;
    CHECK(device->CreateQuery(D3DQUERYTYPE_EVENT,&fence));
    LONGLONG pts=0;
    DWORD size;
    while(readAll(&size,4)) {
        if(!size || size>4194304)return __LINE__;
        ComPtr<IMFMediaBuffer> buf;
        ComPtr<IMFSample> sample;
        CHECK(MFCreateMemoryBuffer(size,&buf));
        BYTE* data=nullptr;
        CHECK(buf->Lock(&data,nullptr,nullptr));
        bool ok=readAll(data,size);
        CHECK(buf->Unlock());
        if(!ok)return __LINE__;
        CHECK(buf->SetCurrentLength(size));
        CHECK(MFCreateSample(&sample));
        CHECK(sample->AddBuffer(buf.Get()));
        CHECK(sample->SetSampleTime(pts));
        CHECK(sample->SetSampleDuration(166667));
        pts+=166667;
        CHECK(decoder->ProcessInput(0,sample.Get(),0));
        for(;;) {
            MFT_OUTPUT_DATA_BUFFER out={};
            DWORD status=0;
            HRESULT hr=decoder->ProcessOutput(0,1,&out,&status);
            if(out.pEvents)out.pEvents->Release();
            ComPtr<IMFSample> decoded;
            decoded.Attach(out.pSample);
            if(hr==MF_E_TRANSFORM_NEED_MORE_INPUT)break;
            if(hr==MF_E_TRANSFORM_STREAM_CHANGE){ CHECK(outputFormat(decoder.Get(),w,h)); continue; }
            CHECK(hr);
            if(!decoded)return __LINE__;
            ComPtr<IMFMediaBuffer> result;
            ComPtr<IDirect3DSurface9> nv12;
            CHECK(decoded->GetBufferByIndex(0,&result));
            CHECK(MFGetService(result.Get(),MR_BUFFER_SERVICE,IID_PPV_ARGS(&nv12)));
            DWORD i=WaitForMultipleObjects(4,waits,FALSE,1000);
            if(i>=4)return __LINE__;
            RECT source={0,0,(LONG)w,(LONG)h};
            CHECK(device->StretchRect(nv12.Get(),&source,slots[i].surface.Get(),nullptr,D3DTEXF_NONE));
            CHECK(fence->Issue(D3DISSUE_END));
            ULONGLONG deadline=GetTickCount64()+100;
            while((hr=fence->GetData(nullptr,0,D3DGETDATA_FLUSH))==S_FALSE) {
                if(GetTickCount64()>=deadline)return __LINE__;
                SwitchToThread();
            }
            CHECK(hr);
            DWORD reply[2]={i,(DWORD)(uintptr_t)slots[i].shared}, written;
            if(!WriteFile(GetStdHandle(STD_OUTPUT_HANDLE),reply,8,&written,nullptr)||written!=8)return __LINE__;
        }
    }
    return 0;
}

extern "C" int ll_direct(const char* id,UINT w,UINT h) {
    CHECK(CoInitializeEx(nullptr,COINIT_MULTITHREADED));
    CHECK(MFStartup(MF_VERSION,MFSTARTUP_LITE));
    int code=stream(id,w,h);
    MFShutdown();
    CoUninitialize();
    return code;
}
