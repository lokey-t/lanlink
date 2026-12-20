// Exercise the *loaded bundle* with no HAL installation or hardware access.
#include <CoreAudio/AudioServerPlugIn.h>
#include <assert.h>
#include <dlfcn.h>
#include <stdio.h>
int main(int argc, char **argv) {
    assert(argc==2);
    void *module=dlopen(argv[1],RTLD_NOW|RTLD_LOCAL);
    if(!module) { fprintf(stderr,"%s\n",dlerror()); return 1; }
    void *(*factory)(CFAllocatorRef,CFUUIDRef)=dlsym(module,"LanLinkMicFactory");
    assert(factory);
    CFUUIDRef declaredType=CFUUIDCreateFromString(NULL,CFSTR("443ABAB8-E7B3-491A-B985-BEB9187030DB"));
    assert(CFEqual(declaredType,kAudioServerPlugInTypeUUID));
    CFRelease(declaredType);
    AudioServerPlugInDriverRef d=factory(NULL,kAudioServerPlugInTypeUUID);
    AudioServerPlugInHostInterface host={0};
    assert(d && !(*d)->Initialize(d,&host));
    AudioObjectPropertyAddress prop={kAudioPlugInPropertyDeviceList,kAudioObjectPropertyScopeGlobal,0};
    UInt32 id,bytes,streams[2];
    assert(!(*d)->GetPropertyData(d,kAudioObjectPlugInObject,0,&prop,0,NULL,4,&bytes,&id) && bytes==4);
    prop.mSelector=kAudioDevicePropertyStreams;
    assert(!(*d)->GetPropertyData(d,id,0,&prop,0,NULL,8,&bytes,streams) && bytes==8);
    prop.mSelector=kAudioDevicePropertyDeviceUID;
    CFStringRef uid;
    assert(!(*d)->GetPropertyData(d,id,0,&prop,0,NULL,sizeof(uid),&bytes,&uid));
    assert(CFEqual(uid,CFSTR("com.lanlink.virtualmic.device")));
    CFRelease(uid);
    assert(!(*d)->StartIO(d,id,7));
    AudioServerPlugInIOCycleInfo cycle={0};
    cycle.mOutputTime.mSampleTime=120;
    cycle.mInputTime.mSampleTime=1080;
    float src[4]={0.375,0.375,-0.5,-0.5},dst[4]={0};
    assert(!(*d)->DoIOOperation(d,id,streams[1],7,kAudioServerPlugInIOOperationWriteMix,2,&cycle,src,NULL));
    assert(!(*d)->DoIOOperation(d,id,streams[0],7,kAudioServerPlugInIOOperationReadInput,2,&cycle,dst,NULL));
    assert(dst[0]==0.375 && dst[1]==0.375 && dst[2]==-0.5 && dst[3]==-0.5);
    assert(!(*d)->StopIO(d,id,7));
    assert(!(*d)->StartIO(d,id,8));
    assert(!(*d)->DoIOOperation(d,id,streams[0],8,kAudioServerPlugInIOOperationReadInput,2,&cycle,dst,NULL));
    assert(!dst[0] && !dst[1] && !dst[2] && !dst[3]);
    assert(!(*d)->StopIO(d,id,8));
    puts("LanLink HAL factory, stream discovery, PCM round trip and restart silence passed");
}
