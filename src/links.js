import net from 'node:net';
import { randomBytes } from 'node:crypto';
import { Peer } from './wire.js';
import { parseToken } from './identity.js';
import { parseDevices } from './adb.js';
import {InputQueue,motionRttSample,PHONE_MOTION_MS} from './input-queue.js';

export const controlMethods = new Set(['input', 'text', 'acquire', 'release', 'keepControl', 'inputReset']);
const validPort = n => Number.isInteger(n) && n > 0 && n < 65536;
const usbSerial = s => typeof s === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,199}$/.test(s) && !s.startsWith('emulator-') && !s.includes('_adb-tls-');

// A second authenticated link shares permissions/ownership with its existing LAN peer.
// Input is never raced or replayed. A lost link resets held keys through the LAN path.
export class LinkManager {
  constructor(service) {
    this.service = service; this.links = new Set(); this.servers = new Set();
    this.pending = new Set(); this.retries = new Map(); this.closed = false;
  }
  wrap(primary) {
    if (primary.lanRequest) return;
    primary.lanRequest = primary.request.bind(primary);
    const send=async(method,args,timeout)=>{
        const link = primary.fastLink;
        // A newly negotiated QUIC channel has no input epoch for a TCP lease.
        // Keep that lease on its original ordered stream until the next acquire/reset.
        if (method==='acquire' || method==='inputReset') primary.tcpLease=!primary.quicConn;
        if (!link || link.peer.closed) {
          if (primary.tcpLease && primary.tcpRequest) return primary.tcpRequest(method,args,timeout);
          return primary.lanRequest(method, args, timeout);
        }
        const routeVersion = primary.routeVersion;
        try { return await link.peer.request(method, args, Math.min(timeout || 15000, 1500)); }
        catch (error) {
          if (link.peer.closed || error.message === '设备响应超时') {
            await this.drop(link);
            // A delayed failure (especially a heartbeat) belongs to the route
            // it used. It must not reset input on a replacement connection.
            if (this.valid(primary) && !primary.fastLink && link.retiredVersion === routeVersion + 1 && primary.routeVersion === link.retiredVersion) {
              // A disconnected stream can reject several moves at once.
              link.resetInput ??= primary.lanRequest('inputReset', {}, 1500).catch(() => {});
              await link.resetInput;
            }
          }
          throw error; // Never repeat a possibly delivered key/click/text operation.
        }
    };
    const measure=(method,args)=>motionRttSample(method,args)&&(!primary.quicConn||primary.tcpLease||!!primary.fastLink);
    const phoneMove = args => primary.info?.platform === 'android' && args.kind === 'move' && args.dx !== undefined;
    primary.inputScheduler=new InputQueue(send,{
      adaptive:true, measure,
      overlap:method=>method==='input'&&!primary.tcpLease&&!primary.fastLink&&this.service.quic?.modern(primary),
      historyMs:args => phoneMove(args) ? PHONE_MOTION_MS : 120,
      motionRoute:args => {
        if (!phoneMove(args) || primary.info.capabilities?.orderedPointer !== 1) return null;
        if (primary.fastLink) return primary.fastLink.peer.closed ? null : primary.fastLink;
        return primary.tcpLease || !primary.quicConn ? primary : null;
      },
    });
    let heartbeat;
    primary.request = (method,args={},timeout)=>{
      // Renewal has no input ordering semantics. Waiting for its network reply
      // must not pause Datagram movement or clicks on a high-latency connection.
      if(method==='keepControl') {
        if(!heartbeat) {
          let start=performance.now(),measureRtt=measure(method,args);
          const routeVersion=primary.routeVersion;
          heartbeat=send(method,args,timeout).catch(error=>{
            // Renewal is idempotent: confirm the current route once before
            // reporting an old route's failure as the end of the control lease.
            if(this.valid(primary) && primary.routeVersion!==routeVersion) {
              start=performance.now();measureRtt=measure(method,args);
              return send(method,args,timeout);
            }
            throw error;
          }).then(result=>{
            if(measureRtt)primary.inputScheduler.feedback({rttMs:performance.now()-start});
            return result;
          }).finally(()=>{heartbeat=null;});
        }
        return heartbeat;
      }
      return controlMethods.has(method)?primary.inputScheduler.request(method,args,timeout):primary.lanRequest(method,args,timeout);
    };
  }
  valid(primary) {
    return !this.closed && !this.service.closing && !this.service.changingGroup && !primary.closed
      && this.service.peers.get(primary.remote.id) === primary && !this.service.group.excluded(primary.remote.id);
  }
  activate(primary, link) {
    if (!this.links.has(link) || link.peer.closed) throw Error('INPUT_ROUTE_CLOSED');
    if (!this.valid(primary)) throw Error('设备连接已结束');
    this.wrap(primary);
    if (primary.fastLink !== link) {
      primary.routeVersion = (primary.routeVersion || 0) + 1;
      link.slowSamples = link.fastSamples = 0;
    }
    primary.fastLink = link; this.service.emit('change');
  }
  async dispatch(primary, link, m) {
    if (!this.valid(primary)) { await this.drop(link); return; }
    if (m.type !== 'request') return;
    if ((link.inFlight = (link.inFlight || 0) + 1) > 32) { await this.drop(link); return; }
    try {
      let result;
      if (m.method === 'linkPing') result = {};
      else if (m.method === 'linkUse') { this.activate(primary, link); result = {}; }
      else if (m.method === 'qualityTransfer' || controlMethods.has(m.method)) result = await this.service.handle(primary, m.method, m.args || {});
      else throw Error('辅助通道不支持此操作');
      if (!link.peer.closed) link.peer.send({ type: 'response', id: m.id, result });
    } catch (error) { if (!link.peer.closed) link.peer.send({ type: 'response', id: m.id, error: error.message }); }
    finally { link.inFlight--; }
  }
  bind(primary, peer, meta) {
    const link = { primary, peer, ...meta }; this.links.add(link); this.wrap(primary);
    peer.on('message', m => this.dispatch(primary, link, m).catch(() => this.drop(link)));
    peer.on('closed', () => this.drop(link));
    link.onPrimaryClosed = () => this.drop(link);
    primary.once('closed', link.onPrimaryClosed);
    return link;
  }
  async offer(primary) {
    if (!this.valid(primary)) throw Error('设备连接已结束');
    if (this.servers.size >= 8) throw Error('辅助通道繁忙');
    const secret = randomBytes(32), server = net.createServer();
    const close = () => { clearTimeout(timer); primary.off('closed', close); server.close(); this.servers.delete(server); };
    const timer = setTimeout(close, 6000); timer.unref(); this.servers.add(server);
    primary.once('closed', close);
    server.on('connection', socket => {
      if (!this.valid(primary)) { socket.destroy(); return; }
      const peer = new Peer(socket, this.service.identity(), secret);
      const link = this.bind(primary, peer, { host: socket.remoteAddress, kind: 'network' });
      peer.on('ready', () => { if (peer.remote.id !== primary.remote.id) this.drop(link); else close(); });
    });
    await new Promise((resolve, reject) => { server.once('error', reject); server.listen(0, this.service.options.host || '0.0.0.0', resolve); });
    return { port: server.address().port, secret: 'lanlink1:' + secret.toString('base64url') };
  }
  async forward(serial, port, reverse = false) {
    if (!validPort(port)) throw Error('辅助通道端口无效');
    const adb = this.service.adb, exe = await adb.locate(); if (!exe) throw Error('未找到 ADB');
    const method = reverse ? 'reverse' : 'forward';
    const assigned = Number((await adb.command(exe, ['-s', serial, method, 'tcp:0', `tcp:${port}`], 3000)).trim());
    if (!validPort(assigned)) throw Error('数据线通道未就绪');
    return { port: assigned, close: () => adb.command(exe, ['-s', serial, method, '--remove', `tcp:${assigned}`], 2000).catch(() => {}) };
  }
  async candidate(id, host, serial) {
    const primary = this.service.peers.get(id);
    if (!primary || !this.valid(primary) || primary.info?.capabilities?.dualLink !== true || this.pending.has(id)
        || [...this.links].filter(l => l.primary === primary).length >= 3) return;
    const key = id + '|' + (serial || host);
    if ((this.retries.get(key) || 0) > Date.now()) return;
    this.retries.set(key, Date.now() + 10000);
    if ([...this.links].some(l => l.primary === primary && !l.peer.closed && (serial ? l.serial === serial : l.host === host))) return;
    this.pending.add(id); let tunnel, link;
    try {
      const info = await primary.request('linkOpen', {}, 3000);
      if (!validPort(info.port)) throw Error('辅助通道协商失败');
      if (serial) tunnel = await this.forward(serial, info.port);
      if (!this.valid(primary)) throw Error('设备连接已结束');
      const socket = net.connect({ host: serial ? '127.0.0.1' : host, port: tunnel?.port || info.port });
      socket.on('error', () => {});
      const peer = new Peer(socket, this.service.identity(), parseToken(info.secret));
      link = this.bind(primary, peer, { host, serial, tunnel, kind: serial ? 'usb' : 'network' });
      await new Promise((resolve, reject) => { peer.once('ready', resolve); peer.once('closed', () => reject(Error('辅助通道连接失败'))); });
      if (peer.remote.id !== id || !this.valid(primary)) throw Error('辅助设备身份不匹配');
      const measure = async fn => { const start = performance.now(); await fn(); return performance.now() - start; };
      const routeVersion = primary.routeVersion;
      let fast = 0, lan = 0;
      for (let i = 0; i < 3; i++) {
        fast += await measure(() => peer.request('linkPing', {}, 1500));
        lan += await measure(() => primary.lanRequest('linkPing', {}, 1500));
      }
      link.rtt = fast / 3; link.lanRtt = lan / 3;
      if (!this.valid(primary) || primary.routeVersion !== routeVersion || !this.links.has(link)) {
        await this.drop(link);
        return;
      }
      if (fast <= lan + 6 && (!primary.fastLink || primary.fastLink.peer.closed || link.rtt + 2 < primary.fastLink.rtt)) {
        await peer.request('linkUse', {}, 1500);
        if (!this.valid(primary) || primary.routeVersion !== routeVersion || !this.links.has(link)) {
          await this.drop(link);
          return;
        }
        this.activate(primary, link);
      }
      this.service.emit('change');
    } catch { if (link) await this.drop(link); else await tunnel?.close(); }
    finally { this.pending.delete(id); }
  }
  async openVerifiedUsb(primary, serial) {
    if (!this.valid(primary)) throw Error('设备连接已结束');
    let tunnel, peer, timer;
    const close = async () => { clearTimeout(timer); peer?.close(); await tunnel?.close(); };
    try {
      const info = await primary.request('linkOpen',{},3000);
      tunnel = await this.forward(serial,info.port);
      const socket = net.connect({host:'127.0.0.1',port:tunnel.port});
      socket.on('error',() => {});
      peer = new Peer(socket,this.service.identity(),parseToken(info.secret));
      await new Promise((resolve,reject) => {
        timer=setTimeout(() => reject(Error('USB 身份验证超时')),2500);
        peer.once('ready',resolve);
        peer.once('closed',() => reject(Error('USB 设备不匹配')));
      });
      clearTimeout(timer);
      if (peer.remote.id !== primary.remote.id || !this.valid(primary)) throw Error('USB 设备不匹配');
      return {peer,close};
    } catch (error) {
      await close();
      throw error;
    }
  }
  async verifyUsb(id, serial) {
    let link;
    try {
      link=await this.openVerifiedUsb(this.service.getPeer(id),serial);
      await link.peer.request('linkPing',{},1500);
      return true;
    } catch { return false; }
    finally { await link?.close(); }
  }
  async tick() {
    if (this.closed || this.scanning) return;
    this.scanning = true;
    try {
      for (const link of [...this.links]) {
        if (!this.valid(link.primary)) { await this.drop(link); continue; }
        try {
          const routeVersion = link.primary.routeVersion;
          const start = performance.now(); await link.peer.request('linkPing', {}, 1200);
          link.rtt = performance.now() - start;
          if (!this.valid(link.primary) || !this.links.has(link) || link.primary.routeVersion !== routeVersion) continue;
          const active = link.primary.fastLink;
          if (active && active !== link) continue;
          const lanStart = performance.now();
          try { await link.primary.lanRequest('linkPing', {}, 1200); }
          catch {
            // Missing comparison data says nothing about the auxiliary path just probed.
            link.slowSamples = link.fastSamples = 0;
            continue;
          }
          if (!this.valid(link.primary) || link.primary.fastLink !== active ||
              link.primary.routeVersion !== routeVersion || !this.links.has(link)) continue;
          link.lanRtt = performance.now() - lanStart;
          if (active === link) {
            link.slowSamples = link.rtt > link.lanRtt * 1.5 + 5 ? (link.slowSamples || 0) + 1 : 0;
            if (link.slowSamples >= 3) await this.drop(link);
          } else {
            link.fastSamples = link.rtt <= link.lanRtt + 2 ? (link.fastSamples || 0) + 1 : 0;
            if (link.fastSamples >= 3) {
              link.fastSamples = 0;
              await link.peer.request('linkUse', {}, 1200);
              if (!this.valid(link.primary) || link.primary.routeVersion !== routeVersion || !this.links.has(link)) {
                await this.drop(link);
                continue;
              }
              this.activate(link.primary, link);
            }
          }
        } catch (error) { if (error.code !== 'QUIC_BUSY') await this.drop(link); }
      }
      const android = [...this.service.peers].filter(([, p]) => p.info?.platform === 'android' && p.info.capabilities?.dualLink === true);
      if (!android.length) return;
      const exe = await this.service.adb.locate(); if (!exe) return;
      const devices = parseDevices(await this.service.adb.command(exe, ['devices', '-l'], 3000));
      for (const [id, primary] of android) {
        if (primary.fastLink?.serial) continue;
        const saved = this.service.config.adbBindings?.[id]?.serial;
        for (const device of devices.filter(d => d.status === 'device' && usbSerial(d.serial)).sort((a, b) => Number(b.serial === saved) - Number(a.serial === saved)).slice(0, 4)) {
          await this.candidate(id, null, device.serial);
          if (primary.fastLink?.serial) break;
        }
      }
    } finally { this.scanning = false; }
  }
  async videoEndpoint(primary, info, optional = false) {
    const link = primary.fastLink;
    if (!link || link.peer.closed) return null;
    if (!link.serial) return { host: link.host, info, close: async () => {}, failed: () => this.drop(link) };
    try {
      const tunnel = await this.forward(link.serial, info.port);
      return { host: '127.0.0.1', info: { ...info, port: tunnel.port }, close: tunnel.close, failed: () => this.drop(link) };
    } catch { if (!optional) await this.drop(link); return null; }
  }
  async reverseVideo(primary, info) {
    const link = primary.fastLink;
    if (!link?.serial || link.peer.closed) return info;
    try {
      const tunnel = await this.forward(link.serial, info.port, true);
      const session = this.service.videoHost.sessions.get(info.id);
      if (!session) { await tunnel.close(); return info; }
      session.tunnel = tunnel;
      let audio = info.audio;
      if (audio) try {
        const soundTunnel = await this.forward(link.serial, audio.port, true);
        if (this.service.videoHost.sessions.get(info.id) === session) {
          session.audioTunnel = soundTunnel;
          audio = { ...audio, usbPort: soundTunnel.port };
        } else await soundTunnel.close();
      } catch { /* Audio can still use the LAN if its USB tunnel is unavailable. */ }
      return { ...info, usbPort: tunnel.port, ...(audio ? {audio} : {}) };
    } catch { await this.drop(link); return info; }
  }
  status(primary) {
    const link = primary.fastLink;
    return link && !link.peer.closed ? (link.serial ? 'USB + 局域网' : '双网络 · 低延迟通道') : primary.quicConn?'QUIC · 局域网':'局域网';
  }
  async drop(link) {
    if (!this.links.delete(link)) return;
    link.primary.off('closed', link.onPrimaryClosed);
    if (link.primary.fastLink === link) {
      link.primary.fastLink = null;
      link.retiredVersion = link.primary.routeVersion = (link.primary.routeVersion || 0) + 1;
      if (this.service.owner?.id === link.primary.remote.id) this.service.native.call('release').catch(() => {});
    }
    link.peer.close(); await link.tunnel?.close(); this.service.emit('change');
  }
  async close() {
    this.closed = true; for (const server of this.servers) server.close(); this.servers.clear();
    await Promise.all([...this.links].map(link => this.drop(link)));
  }
}
