import { EventEmitter } from 'node:events';
import { execFile, spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import os from 'node:os';
import { stopChild } from './child-lifecycle.js';
const root = fileURLToPath(new URL('../', import.meta.url));
const windowsHid = path.join(root, 'runtime', 'hid', 'LanLinkHid.exe');
// Input capture and injection must keep running while a game saturates the CPU.
// Raising priority can be refused (macOS needs root for it); that is not an error.
function prioritize(pid) { try { os.setPriority(pid, os.constants.priority.PRIORITY_ABOVE_NORMAL); } catch {} }
export class NativeBridge extends EventEmitter {
  constructor({ disabled = false } = {}) { super(); this.disabled = disabled; this.pending = new Map(); this.seq = 0; this.capabilities = {}; }
  async start() {
    if (this.disabled) { this.capabilities = { simulated: true }; return; }
    let command, args;
    if (process.platform === 'win32') { command = 'powershell.exe'; args = ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', path.join(root, 'native/windows/bridge.ps1')]; }
    else if (process.platform === 'darwin') { command = path.join(root, 'native/macos/LanLinkBridge'); args = []; }
    else throw new Error('此版本桌面端支持 Windows 和 macOS');
    this.child = spawn(command, args, { windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    this.child.once('spawn', () => { prioritize(this.child.pid); prioritize(process.pid); });
    this.child.on('error', e => this.fail(e)); this.child.on('exit', () => this.fail(new Error('原生控制模块已退出')));
    this.child.stdin.on('error', e => this.fail(e));
    this.child.stderr.on('data', d => this.emit('diagnostic', String(d).slice(0, 1000)));
    createInterface({ input: this.child.stdout }).on('line', line => {
      try { if(line.startsWith('@D ')){const parts=line.split(' '),dx=Number(parts[1]),dy=Number(parts[2]);if(parts.length===3&&Number.isFinite(dx)&&Number.isFinite(dy))this.emit('event',{type:'input',kind:'move',dx,dy});return;}const m = JSON.parse(line); if (m.replyTo) { const p = this.pending.get(m.replyTo); if (p) { clearTimeout(p.timer); this.pending.delete(m.replyTo); m.error ? p.reject(new Error(m.error)) : p.resolve(m.result); } } else this.emit('event', m); } catch {}
    });
    this.capabilities = await this.call('capabilities', {}, 25000);
    if (process.platform === 'darwin') {
      this.capabilities.microphone = false;
      this.mediaChecks = new Map();
    }
    if (process.platform === 'win32' && existsSync(windowsHid)) this.capabilities.hidDirectPairing = true;
    if(this.capabilities.compactMotion===1)await this.call('compactMotion',{enabled:true});
  }
  // Only a feature preflight or a local user action should reach TCC. Never
  // merge stale media fields back into the snapshot from a generic status poll.
  async checkMedia(key, local = false) {
    if (!this.mediaChecks || !['screen','microphone'].includes(key)) return;
    const old = this.mediaChecks.get(key);
    if (old?.pending) return old.pending;
    if (!local && old?.denied) return;
    const check = {};
    this.mediaChecks.set(key, check);
    const update = allowed => {
      this.capabilities[key] = allowed;
      if (key === 'screen') this.capabilities.audio = allowed;
      check.denied = !allowed;
    };
    check.pending = this.call('mediaStatus', {key}, 3000)
      .then(result => update(result.allowed === true), error => { update(false); throw error; })
      .finally(() => { delete check.pending; });
    return check.pending;
  }
  fail(e) { for (const p of this.pending.values()) { clearTimeout(p.timer); p.reject(e); } this.pending.clear(); this.emit('diagnostic', e.message); }
  call(method, args = {}, timeout = 8000) {
    if (this.closing) return Promise.reject(new Error('服务停止'));
    if (this.disabled) {
      if (method === 'clipboardSet') this.simulatedClip = { text: args.text || '', files: args.files || [] };
      if (method === 'screen') return Promise.reject(new Error('模拟模式不提供真实屏幕'));
      return Promise.resolve(method === 'clipboardGet' ? this.simulatedClip || { text: '', files: [] } : method === 'capabilities' ? { simulated: true } : {});
    }
    if (process.platform === 'win32' && method.startsWith('hid-')) return this.callWindowsHid(method, args, timeout);
    if (!this.child || this.child.exitCode !== null) return Promise.reject(new Error('原生模块不可用'));
    return new Promise((resolve, reject) => { const id = String(++this.seq); const timer = setTimeout(() => { this.pending.delete(id); reject(new Error('原生操作超时')); }, timeout); this.pending.set(id, { resolve, reject, timer }); const moving=method==='input'&&['move','relative'].includes(args.kind)&&this.capabilities.compactMotion===1;
      const values=[args.x??0,args.y??0,args.dx??0,args.dy??0];
      if(moving&&values.every(Number.isFinite))this.child.stdin.write(`@M ${id} ${args.kind==='move'?'m':'r'} ${values.join(' ')}\n`);
      else this.child.stdin.write(JSON.stringify({id,method,args})+'\n'); });
  }
  callWindowsHid(method, args, timeout) {
    if (method === 'hid-find-device' || method === 'hid-pair-device') {
      const find = method === 'hid-find-device';
      const value = find ? args.serviceId : args.address;
      const pattern = find ? /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/ : /^[a-f0-9]{12}$/;
      if (typeof value !== 'string' || !pattern.test(value) || !find && ![0,1,2].includes(args.addressType))
        return Promise.reject(new Error('蓝牙连接凭证无效'));
      const command = find ? ['--find', value] : ['--pair', value, String(args.addressType)];
      return new Promise((resolve, reject) => {
        const child = execFile(windowsHid, command, { timeout, windowsHide:true, maxBuffer:4096 }, (error, stdout) => {
          this.hidOperations?.delete(child);
          if (error) { reject(new Error('无法直接连接蓝牙，请在系统蓝牙设置中连接')); return; }
          try { resolve(JSON.parse(stdout)); }
          catch { reject(new Error('无法直接连接蓝牙，请在系统蓝牙设置中连接')); }
        });
        (this.hidOperations ??= new Set()).add(child);
      });
    }
    if (!this.hidChild && method === 'hid-status') return Promise.resolve({});
    if (!this.hidChild && method !== 'hid-start') return Promise.reject(new Error('Windows 蓝牙键鼠组件不可用'));
    if (!this.hidChild) {
      const child = spawn(windowsHid, [], { windowsHide:true, stdio:['pipe','pipe','ignore'] });
      child.once('spawn', () => prioritize(child.pid));
      const pending = this.hidPending = new Map();
      this.hidChild = child;
      const fail = () => {
        if (this.hidChild === child) this.hidChild = null;
        for (const finish of pending.values()) finish(new Error('Windows 蓝牙键鼠组件不可用'));
        pending.clear();
      };
      child.on('error', fail); child.on('exit', fail); child.stdin.on('error', fail);
      createInterface({input:child.stdout}).on('line', line => {
        try {
          const {replyTo, result, error} = JSON.parse(line);
          pending.get(replyTo)?.(error ? new Error(error) : null, result);
        } catch {}
      });
    }
    const pending = this.hidPending, child = this.hidChild, id = String(++this.seq);
    return new Promise((resolve, reject) => {
      const finish = (error, result) => {
        clearTimeout(timer); pending.delete(id);
        if (error) reject(error); else resolve(result);
      };
      const timer = setTimeout(() => {
        finish(new Error('蓝牙键鼠操作超时'));
        // A stalled provider cannot be allowed to send queued input after fallback.
        if (method !== 'hid-status' && this.hidChild === child) {
          this.hidChild = null;
          child.kill();
        }
      }, timeout);
      pending.set(id, finish);
      child.stdin.write(JSON.stringify({id,method,args})+'\n');
    });
  }
  close() {
    if (this.closing) return this.closing;
    this.fail(new Error('服务停止'));
    this.closing = Promise.all([
      stopChild(this.hidChild), stopChild(this.child, {graceful:false}),
      ...[...(this.hidOperations ?? [])].map(child => stopChild(child, {graceful:false})),
    ]).then(() => {});
    return this.closing;
  }
}
