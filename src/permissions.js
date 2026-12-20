import { randomUUID } from 'node:crypto';
import { masterSelection } from './master.js';
import {labels,visiblePermissions,appEnabled,systemReady,keepAliveState} from './permission-policy.js';

function permissionKey(key) {
  if (!Object.hasOwn(labels, key)) throw Error('请选择有效的权限');
  return key;
}

// Opening a guide never grants system, application or per-device permissions.
export function showPermissionGuide(service, key, requester = service.config.id, name = service.config.name, source) {
  permissionKey(key);
  if (key==='microphone') throw Error('请在本机开发者选项中管理麦克风');
  service.permissionNotice = { id: requester, name, permission: key, requestId: randomUUID(), explicit: true, expires: Date.now() + 120000, ...(source ? {source} : {}) };
  service.emit('change');
  return { opened: true };
}

export async function openPermissionGuide(service, id, key) {
  permissionKey(key);
  if (id === service.config.id) return showPermissionGuide(service, key);
  const peer = service.peers.get(id);
  if (!peer || peer.closed || service.group.excluded(id)) throw Error('设备离线，请等待设备重新连接');
  const result = await peer.request('permission-guide-open', { permission: key }, 4000);
  if (result?.opened !== true) throw Error('请升级目标设备后重试');
  return { opened: true, remote: true, name: peer.info?.name || '设备' };
}

export async function togglePermission(service, id, key, enabled) {
  permissionKey(key);
  if (typeof enabled !== 'boolean') throw Error('权限开关无效');
  if (id === service.config.id) return service.settings({ permissions: { [key]: enabled } });
  const peer = service.peers.get(id);
  if (!peer || peer.closed || service.group.excluded(id)) throw Error('设备离线，请等待设备重新连接');
  // Remote switches only change this requester's access to the target device.
  // A target's global application switch is enabled by its local guide.
  return peer.request('permission-toggle', { permission: key, enabled }, 4000);
}

export async function enablePermissionGuide(service, requestId) {
  const request = service.permissionNotice;
  if (!request || request.requestId !== requestId || request.expires <= Date.now()) throw Error('请求已结束，请重新打开权限引导');
  const key = permissionKey(request.permission);
  if (request.id !== service.config.id && service.group.excluded(request.id)) throw Error('设备已移出组');
  // Pointer customization does not grant a peer control of this computer.
  if (request.source === 'mouse-feel') return {};
  const result = await service.settings({ permissions: { [key]: true } });
  if (request.id !== service.config.id) await service.setConsent(request.id, { [key]: true });
  return result;
}

export async function receivePermissionToggle(service, peer, key, enabled) {
  permissionKey(key);
  if (!visiblePermissions.includes(key)) throw Error('请在本机开发者选项中管理麦克风');
  if (typeof enabled !== 'boolean') throw Error('权限开关无效');
  if (enabled && (!appEnabled(service,key) || !service.consent.allowed(peer.remote.id, key))) {
    showPermissionGuide(service, key, peer.remote.id, peer.info?.name);
    return { guideRequired: true };
  }
  return service.setConsent(peer.remote.id, { [key]: enabled });
}

export function permissionReport(service, requester = service.config.id) {
  const caps = service.native.capabilities, local = requester === service.config.id;
  return { version: 1, keepAlive:keepAliveState(process.platform), inputTransport: { schemaVersion:1, networkInputReady:caps.input === true, bluetoothEnabled:service.inputTransport?.preference(requester) !== 'network_only' }, requestPending: service.consent.pending?.has(requester) === true, requestRejected: service.consent.denied?.has(requester) === true, permissions: Object.fromEntries(Object.keys(labels).map(key => [key, {
    supported: true, appEnabled: appEnabled(service,key),
    systemGranted: systemReady(service,key),
    peerAllowed: local ? true : key==='microphone' && !Object.hasOwn(service.config.deviceGrants?.[requester]||{},key)
      ? null : service.consent.allowed(requester, key),
  }])) };
}

export function permissionRows(report) {
  return Object.entries(labels).map(([key, label]) => {
    const p = report?.version === 1 ? report.permissions?.[key] : null;
    const supported = p?.supported !== false;
    const app = p ? (p.appEnabled === true ? '已开启' : p.appEnabled === false ? '未开启' : '未知') : '未知';
    const system = p ? (p.systemGranted === true ? '已就绪' : p.systemGranted === false ? '未就绪' : '未知') : '未知';
    const consent = p ? (p.peerAllowed === true ? '已允许' : p.peerAllowed === false ? '未允许' : '待首次确认') : '未知';
    const state = !supported ? 'unsupported' : !p ? 'unknown' : p.appEnabled === false || p.peerAllowed === false ? 'disabled' : p.appEnabled === true && p.systemGranted === true && p.peerAllowed === true ? 'ready' : p.systemGranted === false ? 'unready' : key==='microphone' && p.systemGranted===true && p.peerAllowed===null ? 'disabled' : 'unknown';
    return { key, label, supported, app, system, consent, state,
      status: !supported ? '不支持' : !p ? '状态未知' : p.appEnabled === false ? '应用未开启' : p.systemGranted === false ? '系统未就绪' : p.peerAllowed === false ? '未允许此电脑' : p.peerAllowed == null ? '待首次确认' : p.appEnabled && p.systemGranted ? '已就绪' : '状态未知' };
  });
}

export async function groupPermissions(service) {
  const masterId = masterSelection(service)?.id;
  const records = new Map([[service.config.id, { name: service.config.name, platform: process.platform }]]);
  for (const [id, value] of Object.entries(service.group.data.members)) if (!service.group.excluded(id)) records.set(id, value);
  for (const [id, value] of Object.entries(service.config.knownDevices || {})) if (!service.group.excluded(id)) records.set(id, value);
  const ordered = [...records];
  const masterIndex = ordered.findIndex(([id]) => id === masterId);
  if (masterIndex > 0) ordered.unshift(...ordered.splice(masterIndex, 1));
  return { devices: await Promise.all(ordered.map(async ([id, info]) => {
    const local = id === service.config.id, peer = service.peers.get(id), online = local || !!peer && !peer.closed;
    let report, message = online ? '' : '设备离线，无法读取当前权限';
    try {
      if (local) { await service.refreshCapabilities(); report = permissionReport(service); }
      else if (online) report = await peer.request('permission-status', {}, 3000);
      if (online && report?.version !== 1) message = '请升级此设备以查看权限';
    } catch { message = '暂时无法读取，请确认设备在线并已升级'; }
    const inputTransport = local ? null : service.inputTransport?.describe(id, report?.permissions?.input);
    const permissions = permissionRows(report).filter(p=>visiblePermissions.includes(p.key));
    if (inputTransport?.readiness.bluetooth === 'ready' && report?.permissions?.input?.appEnabled && report.permissions.input.peerAllowed) {
      const input = permissions.find(row => row.key === 'input');
      Object.assign(input, { system:'已就绪', state:'ready', status:'已就绪' });
    }
    const platform=local ? process.platform : peer?.info?.platform || info.platform;
    const keepAlive=keepAliveState(platform,online && report?.version===1 ? report.keepAlive : null);
    return { id, name: local ? service.config.name : peer?.info?.name || info.name || '设备', platform, keepAlive,
      local, online, master:id === masterId, message, inputTransport, permissions, inboundPermissions:local?[]:permissions.map(({key,label})=>({key,label,allowed:service.consent.allowed(id,key)})), engine: report?.engine || null };
  })) };
}
