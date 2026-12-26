import {randomBytes} from 'node:crypto';
import {createRequire} from 'node:module';
import {existsSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

const worker = ['../runtime/', '../native/core/target/release/']
  .map(dir => fileURLToPath(new URL(dir+'lanlink-video.exe', import.meta.url)));
let api;
function win32() {
  if (api) return api;
  const koffi = createRequire(import.meta.url)('koffi');
  const k = koffi.load('kernel32.dll');
  return api = {
    mapping: k.func('void *CreateFileMappingW(intptr_t,void *,uint32_t,uint32_t,uint32_t,str16)'),
    map: k.func('void *MapViewOfFile(void *,uint32_t,uint32_t,uint32_t,size_t)'),
    unmap: k.func('int UnmapViewOfFile(void *)'),
    close: k.func('int CloseHandle(void *)'),
    semaphore: k.func('void *CreateSemaphoreW(void *,int32_t,int32_t,str16)'),
    release: k.func('int ReleaseSemaphore(void *,int32_t,void *)'),
    view: (ptr,n) => Buffer.from(koffi.view(ptr,n)),
  };
}

// The decoder writes an index and a shared D3D9Ex handle. No CPU pixel mapping.
export function textureSlots(emit) {
  if (process.platform!=='win32') return;
  const exe=process.env.LANLINK_TEST_VIDEO || worker.find(path=>existsSync(path));
  if (!exe) return;
  const id=randomBytes(16).toString('hex'), k=win32(), slots=[], pending=new Set();
  let closed=false, offset=0;
  const record=Buffer.alloc(8);
  function close(){
    if(closed)return;
    closed=true;
    for(const slot of slots)k.close(slot);
  }
  try{
    for(let i=0;i<4;i++){
      const slot=k.semaphore(null,1,1,'Local\\LanLinkDecode-'+id+'-'+i);
      if(!slot)throw Error('GPU semaphore unavailable');
      slots.push(slot);
    }
    return {id,exe,close,push(chunk){
      for(const byte of chunk){
        if(closed)return;
        record[offset++]=byte;
        if(offset!==8)continue;
        offset=0;
        const index=record.readUInt32LE(),texture=record.readUInt32LE(4);
        if(index>=4 || !texture || pending.has(index))throw Error('Invalid GPU slot');
        pending.add(index);
        let released=false;
        emit({texture,release(){
          if(released || closed)return;
          released=true;
          pending.delete(index);
          k.release(slots[index],1,null);
        }});
      }
    }};
  }catch{close();}
}

// This is a private staging area, never the window's persistent mapping.
// A borrowed view is valid until the next notification or close. The viewer
// synchronously copies only the frame actually requested by the window.
export function decoderSlots(size, emit) {
  if (process.platform!=='win32' || process.env.LANLINK_VIDEO_ENGINE==='legacy') return;
  const exe=worker.find(path=>existsSync(path));
  if (!exe) return;
  const id=randomBytes(16).toString('hex'), name='Local\\LanLinkDecode-'+id;
  let address,k,closed=false;
  const handles=[];
  function own(h) {
    if(!h) throw Error('Failed to create video slot');
    handles.push(h);
    return h;
  }
  function close() {
    if(closed)return;
    closed=true;
    if(address)k.unmap(address);
    for(const h of handles)k.close(h);
  }
  try {
    k=win32();
    const mapping=own(k.mapping(-1,null,4,0,size*2,name));
    address=k.map(mapping,4,0,0,size*2);
    if(!address)throw Error('Failed to map video slots');
    const memory=k.view(address,size*2);
    const slots=[0,1].map(i=>own(k.semaphore(null,1,1,name+'-'+i)));
    const header=Buffer.alloc(4);
    let offset=0,previous=-1;
    return {
      exe,id,close,
      get pid(){return offset===4?header.readUInt32LE():null;},
      get started(){return previous>=0;},
      push(chunk) {
        for (const index of chunk) {
          if(closed)return;
          if(offset<4){header[offset++]=index;continue;}
          if(index>1||index===previous)throw Error('Invalid video slot');
          emit(memory.subarray(index*size,(index+1)*size));
          if(!closed && previous>=0 && !k.release(slots[previous],1,null))
            throw Error('Failed to release video slot');
          previous=index;
        }
      },
    };
  } catch {close();}
}
