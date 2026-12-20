import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
const cwd=fileURLToPath(new URL('../',import.meta.url));
const result=process.platform==='win32'
  ? spawnSync('cmd.exe',['/d','/c','scripts\\build-core-windows.cmd'],{cwd,stdio:'inherit'})
  : spawnSync('cargo',['build','--lib','--release','--locked','--offline','--manifest-path','native/core/Cargo.toml'],{cwd,stdio:'inherit'});
if(result.error) throw result.error;
process.exitCode=result.status??1;
