import {createRequire} from 'node:module';
import {existsSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

let loaded;
export function nativeCore(){
  if(process.env.LANLINK_CORE==='legacy')return null;
  if(loaded!==undefined)return loaded;
  const name=process.platform==='win32'?'lanlink_core.dll':
    process.platform==='darwin'?'liblanlink_core.dylib':'liblanlink_core.so';
  const path=['../runtime/','../native/core/target/release/']
    .map(dir=>fileURLToPath(new URL(dir+name,import.meta.url))).find(file=>existsSync(file));
  loaded=null;
  if(path)try{
    const lib=createRequire(import.meta.url)('koffi').load(path);
    if(lib.func('uint32_t ll_core_version()')()!==1)return null;
    const words=lib.func('size_t ll_motion_words()')();
    if(words<3||words>4096)return null;
    loaded={lib,words,
      move:lib.func('int ll_motion_push(void *,size_t,double,double,double)'),
      record:lib.func('size_t ll_bulk_record(void *,size_t,const uint8_t *,const uint8_t *,size_t,const uint8_t *)'),
    };
  }catch{ /* A missing or incompatible local library keeps JS available. */ }
  return loaded;
}
