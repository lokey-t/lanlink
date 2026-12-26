import { randomUUID } from 'node:crypto';
import { hostname } from 'node:os';
import { commitConfig, saveConfig } from './identity.js';
import { masterSelection } from './master.js';
import { initializeLayout } from './layout.js';
import { HidReports, neutralReports } from './hid-report.js';
import { InputQueue } from './input-queue.js';

const validId = id => typeof id === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(id);
const label = name => typeof name === 'string' ? name.replace(/\p{Cc}/gu, ' ').trim().slice(0, 80) : '';
const desktop = () => ['win32', 'darwin'].includes(process.platform);
const edges = ['left', 'right', 'top', 'bottom'];

// A Bluetooth host has no cursor feedback. The controller integrates movement
// over this nominal screen and requires a deliberate push past its border.
export const virtualScreen = Object.freeze({ width: 1920, height: 1080 });
export const edgePush = 240;
// Entering across an edge parks the real cursor against the matching border,
// so the nominal position and the device agree on the axis that was crossed.
export function homeReports(edge) {
  const dx = edge === 'right' ? -127 : edge === 'left' ? 127 : 0, dy = edge === 'bottom' ? -127 : edge === 'top' ? 127 : 0;
  return Array.from({ length: 24 }, () => [1, [0, dx & 255, dy & 255, 0]]);
}

// Devices without LanLink that pair with one group computer's Bluetooth HID
// service. The computer holding the Bluetooth link is the authority for its
// devices; every other member reaches them by asking that computer to relay.
export class ExternalDevices {
  constructor(service) {
    this.service = service;
    this.relays = new Map();
    this.pairing = null;
    this.adding = null;
    this.announced = '';
  }
  get transport() { return this.service.inputTransport; }
  localIds() { return Object.keys(this.transport.records).filter(id => this.transport.record(id).external === true); }
  member(id) { const s = this.service; return !!(s.group.data.members[id] || s.config.knownDevices?.[id] || s.peers.has(id)); }
  remote() {
    const s = this.service, group = s.group.data.id;
    return Object.entries(s.config.externalDevices || {}).filter(([id, device]) => device.group === group && device.host !== s.config.id &&
      !s.group.excluded(device.host) && this.member(device.host) && !this.transport.record(id).external);
  }
  list() {
    const s = this.service, result = [];
    for (const id of this.localIds()) {
      const connected = this.transport.ready(id);
      result.push({ id, name: label(this.transport.record(id).name) || '蓝牙设备', host: s.config.id, hostName: s.config.name, local: true, hostOnline: true, connected, online: connected });
    }
    for (const [id, device] of this.remote()) {
      const peer = s.peers.get(device.host), hostOnline = !!peer && s.currentPeer(peer);
      const connected = hostOnline && peer.externals?.get(id)?.connected === true;
      const hostName = peer?.info?.name || s.group.data.members[device.host]?.name || s.config.knownDevices?.[device.host]?.name || '设备';
      result.push({ id, name: device.name, host: device.host, hostName, local: false, hostOnline, connected, online: connected });
    }
    for (const d of result) {
      const last = s.config.externalLastOnline?.[d.id];
      if (last) d.lastOnline = last;
    }
    return result.sort((a, b) => a.id.localeCompare(b.id, 'en'));
  }
  get(id) { return typeof id === 'string' ? this.list().find(device => device.id === id) : undefined; }
  online(id) { return this.get(id)?.online === true; }
  announcement() {
    return [
      ...this.localIds().map(id => ({ id, name: label(this.transport.record(id).name) || '蓝牙设备', connected: this.transport.ready(id) })),
      ...this.remote().map(([id, device]) => ({ id, name: device.name, host: device.host })),
    ];
  }
  publish(force = false) {
    const s = this.service, devices = this.announcement(), signature = JSON.stringify(devices);
    if (!force && signature === this.announced) return;
    this.announced = signature;
    for (const peer of s.peers.values()) if (s.currentPeer(peer) && !s.group.excluded(peer.remote.id)) try { peer.send({ type: 'externals', devices }); } catch {}
    s.emit('change');
  }
  async receive(peer, devices) {
    if (!Array.isArray(devices) || devices.length > 64) return;
    const s = this.service, sender = peer.remote.id, group = s.group.data.id, live = new Map(), hints = new Map();
    const saved = s.config.externalDevices || {};
    for (const device of devices) {
      const name = label(device?.name);
      if (!validId(device?.id) || !name || this.transport.record(device.id).external) continue;
      const known = saved[device.id]?.group === group ? saved[device.id] : null;
      if (device.host === undefined || device.host === sender) {
        if (!known || known.host === sender || !s.peers.has(known.host)) live.set(device.id, { name, connected: device.connected === true });
      } else if (validId(device.host) && device.host !== s.config.id && !known && this.member(device.host) && !s.group.excluded(device.host) && !s.peers.has(device.host)) {
        // Another member remembers a device whose computer is offline. Its
        // computer corrects this hint the next time it connects.
        hints.set(device.id, { name, host: device.host, group });
      }
    }
    peer.externals = live;
    const next = Object.fromEntries(Object.entries(saved).filter(([id, device]) => device.group === group && device.host !== sender && !live.has(id)));
    for (const [id, device] of live) next[id] = { name: device.name, host: sender, group };
    for (const [id, device] of hints) if (!next[id]) next[id] = device;
    if (Object.keys(next).length > 64) return;
    if (JSON.stringify(next) !== JSON.stringify(saved)) {
      await commitConfig(s.dir, s.config, () => ({ externalDevices: next }));
      if (!s.currentPeer(peer)) return;
      const session = s.activeSession;
      if (session?.transport === 'relay' && !this.get(session.id)) await s.returnLocal();
      await initializeLayout(s);
      this.publish();
    }
    s.emit('change');
  }

  // ----- adding a device (runs on whichever member the user is holding) -----
  addHost() {
    const s = this.service, id = masterSelection(s)?.id || (desktop() ? s.config.id : null);
    if (!id) throw Error('请先在组内选择一台 Windows 或 Mac 电脑作为主设备');
    return id;
  }
  addNotice() { return this.adding?.expires > Date.now() ? this.adding : null; }
  requireAdding(requestId) {
    const adding = this.addNotice();
    if (!adding || adding.requestId !== requestId) throw Error('添加请求已结束，请重新添加');
    return adding;
  }
  hostPeer(id, message) {
    try { return this.service.getPeer(id); } catch { throw Error(message); }
  }
  async addStart() {
    const s = this.service, host = this.addHost(), local = host === s.config.id;
    let result, hostName = s.config.name;
    if (local) result = await this.pairStart(null);
    else {
      const peer = this.hostPeer(host, '主设备不在线，无法添加蓝牙设备');
      if (peer.info?.capabilities?.externalDevices !== 1) throw Error('请升级主设备的 LanLink 后重试');
      result = await peer.request('external-pair-start', {}, 12000);
      hostName = peer.info?.name || '主设备';
    }
    if (typeof result?.requestId !== 'string' || typeof result.name !== 'string') throw Error('主设备的蓝牙服务未就绪');
    this.adding = { requestId: result.requestId, host, local, hostName, name: result.name.slice(0, 120), expires: Date.now() + 180000 };
    s.emit('change');
    return this.adding;
  }
  async addStatus(requestId) {
    const adding = this.requireAdding(requestId);
    const result = adding.local ? await this.pairStatus(null, requestId)
      : await this.hostPeer(adding.host, '主设备已离线，请重新添加').request('external-pair-status', { requestId }, 4000);
    return { detected: result?.detected === true, count: Number(result?.count) || 0 };
  }
  async addFinish(requestId, name) {
    const adding = this.requireAdding(requestId);
    const result = adding.local ? await this.pairFinish(null, requestId, name)
      : await this.hostPeer(adding.host, '主设备已离线，请重新添加').request('external-pair-finish', { requestId, name }, 12000);
    if (this.adding === adding) this.adding = null;
    this.service.emit('change');
    return { id: result.id, name: result.name, hostName: adding.hostName };
  }
  addCancel(requestId) {
    const adding = this.adding;
    if (!adding || requestId && adding.requestId !== requestId) return {};
    this.adding = null;
    if (adding.local) this.pairCancel(null, adding.requestId);
    else this.service.peers.get(adding.host)?.request('external-pair-cancel', { requestId: adding.requestId }, 3000).catch(() => {});
    this.service.emit('change');
    return {};
  }

  // ----- pairing (runs on the computer that owns the Bluetooth link) -----
  candidates() {
    const s = this.service, t = this.transport;
    const reserved = new Set([
      ...Object.keys(t.records).map(id => t.record(id).host).filter(Boolean),
      ...[...t.claims.values()].filter(claim => s.currentPeer(claim.peer)).map(claim => claim.host),
    ]);
    return [...t.hosts].filter(([key, host]) => !reserved.has(key) && host.hostConnected === true && host.reportSubscribed === true && host.bonded !== false);
  }
  requirePairing(peer, requestId) {
    const pairing = this.pairing, by = peer ? peer.remote.id : this.service.config.id;
    if (!pairing || pairing.requestId !== requestId || pairing.by !== by || pairing.until < Date.now()) throw Error('添加请求已结束，请重新添加');
    return pairing;
  }
  async pairStart(peer) {
    const s = this.service, t = this.transport;
    let { adapter } = await t.advertise(true);
    const blocked = () => ['unauthorized', 'powered_off', 'unsupported'].includes(adapter.reason);
    for (let i = 0; i < 3 && !adapter.hidServiceReady && !blocked(); i++) {
      await new Promise(resolve => setTimeout(resolve, 350));
      ({ adapter } = await t.refresh());
    }
    if (adapter.peripheralSupported === false || !adapter.hidServiceReady || blocked())
      throw Error(adapter.reason === 'powered_off' ? '主设备的蓝牙已关闭，请先打开蓝牙' : adapter.reason === 'unauthorized' ? '主设备尚未允许 LanLink 使用蓝牙' : '主设备的蓝牙服务未就绪');
    if (peer && !s.currentPeer(peer)) throw Error('设备连接已结束');
    this.pairing = { requestId: randomUUID(), by: peer ? peer.remote.id : s.config.id, until: Date.now() + 180000 };
    return { requestId: this.pairing.requestId, name: process.platform === 'darwin' ? 'LanLink' : hostname(), hostName: s.config.name };
  }
  async pairStatus(peer, requestId) {
    this.requirePairing(peer, requestId);
    await this.transport.refresh();
    const found = this.candidates();
    return { detected: found.length === 1 && found[0][1].ready === true, count: found.length };
  }
  async pairFinish(peer, requestId, name) {
    const s = this.service, t = this.transport, pairing = this.requirePairing(peer, requestId);
    name = label(name) || '蓝牙设备';
    await t.refresh();
    const found = this.candidates();
    if (!found.length) throw Error('尚未检测到新的蓝牙连接，请在要添加的设备上连接主设备的蓝牙');
    if (found.length > 1) throw Error('检测到多个尚未绑定的蓝牙连接，请只保留要添加的设备');
    const [key] = found[0];
    await s.configure(() => t.save(undefined, { external: true, name, host: key, confirmed: true }));
    const id = this.localIds().find(candidate => t.record(candidate).host === key);
    if (!id) throw Error('蓝牙设备保存失败，请重试');
    if (this.pairing === pairing) this.pairing = null;
    this.publish(true);
    return { id, name };
  }
  pairCancel(peer, requestId) {
    const by = peer ? peer.remote.id : this.service.config.id;
    if (this.pairing?.requestId === requestId && this.pairing.by === by) this.pairing = null;
    return {};
  }
  async remove(id) {
    const s = this.service, device = this.get(id);
    if (!device) throw Error('蓝牙设备不存在或已被移除');
    if (device.local) return this.removeLocal(id);
    await this.hostPeer(device.host, '蓝牙设备所连接的电脑不在线，无法移除').request('external-remove', { id }, 8000);
    return {};
  }
  async removeLocal(id) {
    const s = this.service, t = this.transport;
    if (!validId(id) || !t.record(id).external) throw Error('蓝牙设备不存在或已被移除');
    this.end(this.relays.get(id), true);
    await s.configure(() => t.save(id, { remove: true }));
    await initializeLayout(s);
    this.publish(true);
    return {};
  }

  // ----- relay (runs on the computer that owns the Bluetooth link) -----
  permit(peer) {
    const s = this.service;
    if (s.config.dissolvedGroups?.[s.group.data.id]) throw Error('当前组已解散');
    if (s.group.excluded(peer.remote.id) || !s.currentPeer(peer)) throw Error('设备连接已结束');
    s.consent.require(peer.remote.id, peer.info?.name, 'input');
    if (!s.config.permissions.input) throw Error('PERMISSION_REQUIRED: 蓝牙设备所连接的电脑尚未允许键鼠控制');
  }
  busy(id) {
    const relay = this.relays.get(id);
    return !!relay && relay.until > Date.now() && this.service.currentPeer(relay.peer);
  }
  async acquire(peer, a) {
    const s = this.service, t = this.transport;
    if (!validId(a.id) || !t.record(a.id).external) throw Error('蓝牙设备不存在或已被移除');
    if (typeof a.session !== 'string' || a.session.length !== 36) throw Error('蓝牙设备控制请求无效');
    this.permit(peer);
    if (s.active === a.id || s.controlIntent?.id === a.id) throw Error('CONTROL_CONFLICT: 蓝牙设备所连接的电脑正在控制它');
    const current = this.relays.get(a.id);
    if (current && current.peer !== peer && this.busy(a.id)) throw Error('CONTROL_CONFLICT: 该蓝牙设备正在被其他设备控制');
    if (!t.ready(a.id)) await t.refresh();
    const host = t.host(a.id);
    if (!s.currentPeer(peer)) throw Error('设备连接已结束');
    if (!t.ready(a.id) || !host) throw Error('BLUETOOTH_NOT_READY: 蓝牙设备尚未连接到它所绑定的电脑');
    await t.send(host, neutralReports);
    if (edges.includes(a.home)) await t.send(host, homeReports(a.home));
    const encoder = new HidReports();
    const relay = { id: a.id, peer, session: a.session, host, until: Date.now() + 4000 };
    relay.queue = new InputQueue(async (_method, event) => {
      if (this.relays.get(a.id) !== relay) return;
      await t.send(relay.host, encoder.encode(event));
    }, { adaptive: false, motionInterval: 12 });
    this.end(this.relays.get(a.id));
    this.relays.set(a.id, relay);
    s.emit('change');
    return { ...virtualScreen };
  }
  lease(peer, a) {
    const relay = this.relays.get(a.id);
    if (!relay || relay.peer !== peer || relay.session !== a.session || relay.until < Date.now()) throw Error('请先取得控制权');
    this.permit(peer);
    relay.until = Date.now() + 4000;
    return relay;
  }
  async input(peer, a, validateInput) {
    const relay = this.lease(peer, a), event = a.input;
    if (event?.kind === 'move') {
      if (![event.dx, event.dy].every(n => Number.isFinite(n) && Math.abs(n) <= 32000)) throw Error('输入事件无效');
      // Movement is paced by the Bluetooth link; the controller must not wait for it.
      relay.queue.request('input', { kind: 'move', dx: event.dx, dy: event.dy }).catch(() => this.end(relay, true));
      return {};
    }
    const checked = validateInput(event);
    if (checked.kind === 'move') throw Error('输入事件无效');
    try { await relay.queue.request('input', checked); }
    catch (error) { this.end(relay, true); throw Error('BLUETOOTH_NOT_READY: 蓝牙设备连接已中断'); }
    return {};
  }
  async keep(peer, a) {
    const relay = this.lease(peer, a);
    if (!this.transport.ready(a.id)) { this.end(relay, true); throw Error('BLUETOOTH_NOT_READY: 蓝牙设备连接已中断'); }
    return {};
  }
  release(peer, a) {
    const relay = this.relays.get(a.id);
    if (relay && relay.peer === peer && (!a.session || relay.session === a.session)) this.end(relay);
    return {};
  }
  end(relay, notify = false) {
    if (!relay || this.relays.get(relay.id) !== relay) return;
    this.relays.delete(relay.id);
    this.transport.send(relay.host, neutralReports).catch(() => {});
    if (notify && !relay.peer.closed) try { relay.peer.send({ type: 'control-ended', session: relay.session }); } catch {}
    this.service.emit('change');
  }
  dropPeer(peer) {
    for (const relay of [...this.relays.values()]) if (relay.peer === peer) this.end(relay);
    if (this.pairing?.by === peer.remote?.id) this.pairing = null;
  }
  tick() {
    const now = Date.now();
    const { config, dir } = this.service;
    const seen = {}, connected = new Set();
    for (const device of this.list()) {
      const last = config.externalLastOnline?.[device.id];
      if (device.online) connected.add(device.id);
      if ((device.online && (!last || now - last >= 60000)) || (!device.online && this.onlineIds?.has(device.id))) seen[device.id] = now;
      else if (last) seen[device.id] = last;
    }
    this.onlineIds = connected;
    if (JSON.stringify(seen) !== JSON.stringify(config.externalLastOnline || {})) {
      config.externalLastOnline = seen;
      saveConfig(dir, config).catch(e => this.service.log(e.message));
    }
    for (const relay of [...this.relays.values()]) if (relay.until < now || !this.service.currentPeer(relay.peer)) this.end(relay);
    if (this.pairing?.until < now) this.pairing = null;
    if (this.adding && this.adding.expires < now) { this.adding = null; this.service.emit('change'); }
    this.publish();
  }
  reset() {
    for (const relay of [...this.relays.values()]) this.end(relay);
    this.pairing = null; this.adding = null; this.announced = '';
  }
}
