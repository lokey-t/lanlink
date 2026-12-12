import { createRequire } from 'node:module';
import { closeSync, constants, fstatSync, openSync } from 'node:fs';
import path from 'node:path';

const require = createRequire(import.meta.url);
const surfaceBytes = 4096 * 2048 * 4;
let windows, mac;

// macOS: the UI creates a private file of the fixed surface size and maps it.
// The path only arrives over local desktop RPC; it must still be a regular
// file of this user that no other account can open.
function openMacSurface(name) {
  if (!path.isAbsolute(name) || !/^LanLinkVideo-[a-f0-9]{32}\.surface$/.test(path.basename(name))) return null;
  let descriptor;
  try {
    descriptor = openSync(name, constants.O_RDWR | constants.O_NOFOLLOW);
    const info = fstatSync(descriptor);
    if (!info.isFile() || info.uid !== process.getuid() || info.size !== surfaceBytes || info.mode & 0o077) return null;
    if (!mac) {
      const koffi = require('koffi');
      const system = koffi.load('/usr/lib/libSystem.B.dylib');
      mac = {
        view: (address, length) => Buffer.from(koffi.view(address, length)),
        failed: address => !address || koffi.address(address) === 0xFFFFFFFFFFFFFFFFn,
        map: system.func('void *mmap(void *address, size_t length, int protection, int flags, int descriptor, int64_t offset)'),
        unmap: system.func('int munmap(void *address, size_t length)'),
      };
    }
    const address = mac.map(null, surfaceBytes, 3, 1, descriptor, 0);
    if (mac.failed(address)) return null;
    let buffer;
    try { buffer = mac.view(address, surfaceBytes); }
    catch (error) { mac.unmap(address, surfaceBytes); throw error; }
    return {
      write(frame) {
        if (frame.length > surfaceBytes) throw Error('视频帧超出显示缓冲');
        frame.copy(buffer);
      },
      close() { mac.unmap(address, surfaceBytes); },
    };
  } catch { return null; }
  finally { if (descriptor !== undefined) closeSync(descriptor); }
}

// The UI owns this per-window mapping. Only local desktop RPC passes its name.
export function openVideoSurface(name) {
  if (process.platform === 'darwin' && typeof name === 'string') return openMacSurface(name);
  if (process.platform !== 'win32' || typeof name !== 'string' || !/^Local\\LanLinkVideo-[a-f0-9]{32}$/.test(name)) return null;
  try {
    if (!windows) {
      const koffi = require('koffi');
      const kernel = koffi.load('kernel32.dll');
      windows = {
        view: (address, length) => Buffer.from(koffi.view(address, length)),
        open: kernel.func('void *OpenFileMappingW(uint32_t access, int inherit, str16 name)'),
        map: kernel.func('void *MapViewOfFile(void *handle, uint32_t access, uint32_t high, uint32_t low, size_t size)'),
        unmap: kernel.func('int UnmapViewOfFile(void *address)'),
        close: kernel.func('int CloseHandle(void *handle)'),
      };
    }
    const handle = windows.open(2, 0, name);
    if (!handle) return null;
    let address;
    try { address = windows.map(handle, 2, 0, 0, surfaceBytes); }
    finally { windows.close(handle); }
    if (!address) return null;
    let buffer;
    try { buffer = windows.view(address, surfaceBytes); }
    catch (error) { windows.unmap(address); throw error; }
    return {
      write(frame) {
        if (frame.length > surfaceBytes) throw Error('视频帧超出显示缓冲');
        frame.copy(buffer);
      },
      close() { windows.unmap(address); },
    };
  } catch { return null; }
}
