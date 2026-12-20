// Core Audio ABI adapter. The HAL owns a single fixed-rate duplex device.
#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreAudio/AudioHardwareBase.h>
#include <mach/mach_time.h>
#include <stdatomic.h>
#include <string.h>
#include <math.h>
#include "../mic.h"

enum { Plugin = kAudioObjectPlugInObject, Device = 2, Input = 3, Output = 4, Period = 4096 };
#define UID CFSTR("com.lanlink.virtualmic.device")
#define NAME CFSTR("LanLink Virtual Microphone")
typedef AudioServerPlugInDriverRef Driver;
typedef const AudioObjectPropertyAddress *Address;
typedef const AudioServerPlugInIOCycleInfo *Cycle;
static AudioServerPlugInDriverInterface impl;
static AudioServerPlugInDriverInterface *table = &impl;
static LLTimeline audio;
static atomic_uint refs = 1, running;
static atomic_bool enabled[2] = {true,true};
static double ticksPerFrame;
static uint64_t origin;
static const AudioStreamBasicDescription format = {
    48000, kAudioFormatLinearPCM, kAudioFormatFlagsNativeFloatPacked, 8, 1, 8, 2, 32, 0
};

static ULONG add(void *d) { return ++refs; }
static ULONG release(void *d) { return --refs; }
static HRESULT query(void *d, REFIID iid, LPVOID *out) {
    if (!out) return E_POINTER;
    CFUUIDRef id = CFUUIDCreateFromUUIDBytes(NULL, iid);
    bool ok = CFEqual(id, IUnknownUUID) || CFEqual(id, kAudioServerPlugInDriverInterfaceUUID);
    CFRelease(id);
    *out = ok ? &table : NULL;
    if (ok) add(d);
    return ok ? S_OK : E_NOINTERFACE;
}
void *LanLinkMicFactory(CFAllocatorRef allocator, CFUUIDRef type) {
    return type && CFEqual(type, kAudioServerPlugInTypeUUID) ? &table : NULL;
}
static OSStatus init(Driver d, AudioServerPlugInHostRef host) {
    mach_timebase_info_data_t info;
    mach_timebase_info(&info);
    ticksPerFrame = 1e9 * info.denom / info.numer / 48000.;
    origin = mach_absolute_time();
    return noErr;
}
static OSStatus create(Driver d, CFDictionaryRef props, const AudioServerPlugInClientInfo *c,
                       AudioObjectID *id) { return kAudioHardwareUnsupportedOperationError; }
static OSStatus destroy(Driver d, AudioObjectID id) { return kAudioHardwareUnsupportedOperationError; }
static OSStatus client(Driver d, AudioObjectID id, const AudioServerPlugInClientInfo *c) {
    return id == Device ? noErr : kAudioHardwareBadDeviceError;
}
static OSStatus configure(Driver d, AudioObjectID id, UInt64 action, void *data) {
    return kAudioHardwareUnsupportedOperationError;
}

// Size queries, existence checks and reads share the same property table.
static OSStatus property(AudioObjectID id, Address a, UInt32 qsize, const void *q,
                         UInt32 cap, UInt32 *size, void *out) {
    if (!a || !size || id < Plugin || id > Output) return kAudioHardwareBadObjectError;
    #define DATA(ptr,n) do { *size=(n); if(out){ if(cap<*size) return kAudioHardwareBadPropertySizeError; \
        if(*size) memcpy(out,ptr,*size); } return noErr; } while(0)
    #define VAL(type,x) do { type v=(x); DATA(&v,sizeof(v)); } while(0)
    #define NUM(x) VAL(UInt32,x)
    #define STR(x) VAL(CFStringRef,x)
    const UInt32 key = a->mSelector;
    const bool input = a->mScope == kAudioObjectPropertyScopeInput;
    const bool output = a->mScope == kAudioObjectPropertyScopeOutput;
    const AudioObjectID streams[] = {Input, Output};
    switch (key) {
        case kAudioObjectPropertyBaseClass: NUM(kAudioObjectClassID);
        case kAudioObjectPropertyClass: NUM(id==Plugin ? kAudioPlugInClassID :
                                             id==Device ? kAudioDeviceClassID : kAudioStreamClassID);
        case kAudioObjectPropertyOwner: NUM(id==Plugin ? kAudioObjectUnknown : id==Device ? Plugin : Device);
        case kAudioObjectPropertyManufacturer: STR(CFSTR("LanLink"));
        case kAudioObjectPropertyName: STR(NAME);
        case kAudioObjectPropertyOwnedObjects:
            if (id == Plugin) NUM(Device);
            if (id == Device) DATA(streams+output, input||output ? 4 : 8);
            *size=0; return noErr;
    }
    if (id == Plugin) switch (key) {
        case kAudioPlugInPropertyBundleID: STR(CFSTR("com.lanlink.virtualmic"));
        case kAudioPlugInPropertyDeviceList: NUM(Device);
        case kAudioPlugInPropertyTranslateUIDToDevice: {
            if (out && (!q || qsize != sizeof(CFStringRef))) return kAudioHardwareBadPropertySizeError;
            CFStringRef uid = q && qsize==sizeof(CFStringRef) ? *(const CFStringRef *)q : NULL;
            NUM(uid && CFEqual(uid,UID) ? Device : kAudioObjectUnknown);
        }
        case kAudioPlugInPropertyBoxList:
        case kAudioPlugInPropertyClockDeviceList: *size=0; return noErr;
        case kAudioPlugInPropertyTranslateUIDToBox:
        case kAudioPlugInPropertyTranslateUIDToClockDevice: NUM(kAudioObjectUnknown);
    }
    if (id == Device) switch (key) {
        case kAudioDevicePropertyDeviceUID: STR(UID);
        case kAudioDevicePropertyModelUID: STR(CFSTR("com.lanlink.virtualmic.model"));
        case kAudioDevicePropertyTransportType: NUM(kAudioDeviceTransportTypeVirtual);
        case kAudioDevicePropertyRelatedDevices: NUM(Device);
        case kAudioDevicePropertyClockDomain:
        case kAudioDevicePropertyIsHidden:
        case kAudioDevicePropertySafetyOffset:
        case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice: NUM(0);
        case kAudioDevicePropertyDeviceCanBeDefaultDevice: NUM(input);
        case kAudioDevicePropertyDeviceIsAlive: NUM(1);
        case kAudioDevicePropertyDeviceIsRunning: NUM(running != 0);
        case kAudioDevicePropertyLatency: NUM(input ? 960 : 0);
        case kAudioDevicePropertyZeroTimeStampPeriod: NUM(Period);
        case kAudioDevicePropertyNominalSampleRate: VAL(Float64,48000.);
        case kAudioDevicePropertyAvailableNominalSampleRates: VAL(AudioValueRange,((AudioValueRange){48000,48000}));
        case kAudioDevicePropertyStreams: DATA(streams+output, input||output ? 4 : 8);
        case kAudioObjectPropertyControlList: *size=0; return noErr;
        case kAudioDevicePropertyPreferredChannelsForStereo: {
            UInt32 channels[]={1,2}; DATA(channels,sizeof(channels));
        }
    }
    if (id == Input || id == Output) switch (key) {
        case kAudioStreamPropertyIsActive: NUM(enabled[id-Input]);
        case kAudioStreamPropertyDirection: NUM(id == Input);
        case kAudioStreamPropertyTerminalType: NUM(id==Input ? kAudioStreamTerminalTypeMicrophone :
                                                    kAudioStreamTerminalTypeLine);
        case kAudioStreamPropertyStartingChannel: NUM(1);
        case kAudioStreamPropertyLatency: NUM(0);
        case kAudioStreamPropertyVirtualFormat:
        case kAudioStreamPropertyPhysicalFormat: DATA(&format,sizeof(format));
        case kAudioStreamPropertyAvailableVirtualFormats:
        case kAudioStreamPropertyAvailablePhysicalFormats: {
            AudioStreamRangedDescription range={format,{48000,48000}}; DATA(&range,sizeof(range));
        }
    }
    return kAudioHardwareUnknownPropertyError;
}
static Boolean has(Driver d, AudioObjectID id, pid_t pid, Address a) {
    UInt32 n;
    return property(id,a,0,NULL,0,&n,NULL)==noErr;
}
static OSStatus writable(Driver d, AudioObjectID id, pid_t pid, Address a, Boolean *ok) {
    if (!has(d,id,pid,a)) return kAudioHardwareUnknownPropertyError;
    *ok = (id==Input || id==Output) && a->mSelector==kAudioStreamPropertyIsActive;
    return noErr;
}
static OSStatus sizeOf(Driver d, AudioObjectID id, pid_t pid, Address a, UInt32 n, const void *q, UInt32 *size) {
    return property(id,a,n,q,0,size,NULL);
}
static OSStatus get(Driver d, AudioObjectID id, pid_t pid, Address a, UInt32 n, const void *q,
                    UInt32 cap, UInt32 *size, void *out) {
    return property(id,a,n,q,cap,size,out);
}
static OSStatus set(Driver d, AudioObjectID id, pid_t pid, Address a, UInt32 n, const void *q,
                    UInt32 size, const void *data) {
    Boolean ok=false;
    if (writable(d,id,pid,a,&ok) || !ok) return kAudioHardwareUnsupportedOperationError;
    if (!data || size!=4) return kAudioHardwareBadPropertySizeError;
    enabled[id-Input] = *(const UInt32 *)data != 0;
    if (!enabled[id-Input]) ll_clear(&audio);
    return noErr;
}
static OSStatus start(Driver d, AudioObjectID id, UInt32 clientID) {
    if (id!=Device) return kAudioHardwareBadDeviceError;
    if (atomic_fetch_add(&running,1)==0) ll_clear(&audio);
    return noErr;
}
static OSStatus stop(Driver d, AudioObjectID id, UInt32 clientID) {
    if (id!=Device || !running) return kAudioHardwareIllegalOperationError;
    if (atomic_fetch_sub(&running,1)==1) ll_clear(&audio);
    return noErr;
}
static OSStatus timestamp(Driver d, AudioObjectID id, UInt32 clientID, Float64 *sample, UInt64 *host, UInt64 *seed) {
    *sample = floor((mach_absolute_time()-origin)/(ticksPerFrame*Period))*Period;
    *host = origin + (UInt64)(*sample*ticksPerFrame);
    *seed = 1;
    return noErr;
}
static OSStatus will(Driver d, AudioObjectID id, UInt32 clientID, UInt32 op, Boolean *doIt, Boolean *inPlace) {
    *doIt = op==kAudioServerPlugInIOOperationReadInput || op==kAudioServerPlugInIOOperationWriteMix;
    *inPlace = true;
    return noErr;
}
static OSStatus boundary(Driver d, AudioObjectID id, UInt32 cid, UInt32 op, UInt32 count, Cycle info) { return noErr; }
static OSStatus io(Driver d, AudioObjectID id, AudioObjectID stream, UInt32 cid, UInt32 op, UInt32 count,
                   Cycle info, void *data, void *secondary) {
    if (id!=Device || !data || !info) return kAudioHardwareIllegalOperationError;
    if (stream==Input && op==kAudioServerPlugInIOOperationReadInput) {
        double at=info->mInputTime.mSampleTime;
        if (running && enabled[0] && at>=0 && at<0x1p48) ll_capture(&audio,(uint64_t)at,data,count);
        else memset(data,0,(size_t)count*8);
    } else if (stream==Output && op==kAudioServerPlugInIOOperationWriteMix) {
        double at=info->mOutputTime.mSampleTime;
        if (running && enabled[1] && at>=0 && at<0x1p48) ll_render(&audio,(uint64_t)at,data,count);
    } else return kAudioHardwareUnsupportedOperationError;
    return noErr;
}
static AudioServerPlugInDriverInterface impl = {
    NULL,query,add,release,init,create,destroy,client,client,configure,configure,
    has,writable,sizeOf,get,set,start,stop,timestamp,will,boundary,io,boundary
};
