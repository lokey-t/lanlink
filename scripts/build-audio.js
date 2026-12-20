import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
const cwd=fileURLToPath(new URL('../',import.meta.url));
const result=process.platform==='win32'
  ? spawnSync('cmd.exe',['/d','/c','scripts\\build-audio-windows.cmd'],{cwd,stdio:'inherit'})
  : spawnSync('cargo',['build','--release','--locked','--offline','--manifest-path','native/audio-engine/Cargo.toml'],{cwd,stdio:'inherit'});
if(result.error) throw result.error;
process.exitCode=result.status??1;
