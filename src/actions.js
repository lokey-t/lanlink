import {saveMouseFeel,checkMousePermission} from './mouse-feel.js';
import { parseToken, saveConfig } from './identity.js';
import { ConnectionQuality, analyzeConnection } from './connection-quality.js';
import { startDiscovery } from './discovery.js';
import qrcode from '../vendor/qrcode.mjs';
import { Group } from './group.js';
import { AdbManager } from './adb.js';
import { groupPermissions, openPermissionGuide, togglePermission, enablePermissionGuide } from './permissions.js';
import {editLayoutPositions,initializeLayout,reachableLayoutEdges} from './layout.js';
import {applySettings} from './settings.js';
import {initializeMaster} from './master.js';
import {exportLogs} from './log-export.js';

// Shared application operations. Desktop calls them directly through restricted IPC;
// the optional developer HTTP harness delegates to the same implementation.
export function createActions(service, { nativeVideoSurface = false } = {}) {
  const adb = service.adb || new AdbManager(service);
  const quality = new ConnectionQuality(service);
  const qualityAction = run => async args => { await quality.load(); return run(args); };
  const actions = {
    state: () => service.state(),
    'media-status': async a => {
      if (!nativeVideoSurface || !['screen','microphone'].includes(a.key)) throw Error('仅限本机');
      await service.native.checkMedia?.(a.key, true);
      service.audioSharing.schedule();
      return {};
    },
    'developer-microphone': async a => {
      if (a.enabled === true) await service.native.checkMedia?.('microphone', true);
      return service.audioSharing.setMicrophoneTesting(a.enabled);
    },
    'audio-route': a => service.audioSharing.change(a),
    'connection-quality': a => analyzeConnection(service.peers.get(a.id)),
    'quality-state': qualityAction(() => quality.state()),
    'quality-start': qualityAction(a => quality.start(a.id)),
    'quality-stop': qualityAction(() => quality.stop()),
    'quality-export': qualityAction(() => quality.export()),
    'logs-export': () => exportLogs(service),
    'update-check':()=>service.updater.check(),
    'update-reminder':a=>service.updater.deferPrompt(a),
    'update-install':a=>service.updater.beginInstall(a),
    'stage-list':()=>({files:service.staging.list(),outgoing:service.staging.outgoingList()}),
    'stage-outgoing-list':()=>({files:service.staging.outgoingList()}),
    'stage-outgoing-retry':a=>service.staging.retryOutgoing(a.id),
    'stage-outgoing-cancel':a=>service.staging.cancelOutgoing(a.id),
    'stage-outgoing-remove':a=>service.staging.removeOutgoing(a.id),
    'stage-cancel':a=>service.staging.cancel(a.id),
    'stage-preview-decide':a=>service.staging.decide(a.token,a.accepted===true),
    'stage-decline':async a=>{await service.staging.cancel(a.id);return service.staging.remove(a.id);},
    'stage-save':a=>service.staging.saveTo(a.id,a.destination),
    'stage-share':a=>service.staging.share(a.id,a.files,a.start!==false,a.session),
    'stage-drag-end':a=>{service.staging.end(a.session);return {};},
    'stage-edge':async a=>{
      const check=()=>{if(!service.config.master||reachableLayoutEdges(service)[a.edge]!==a.id)throw Error('设备已不在此边缘');};
      check();
      if(service.config.switchMode==='hotkey'&&!service.edgeHotkeyHeld())throw Error('请按住设置的切换快捷键');
      const deadline=Date.now()+8000;
      while(service.switching&&Date.now()<deadline)await new Promise(r=>setTimeout(r,30));
      check();
      if(service.active!==a.id)await service.switchTo(a.id,a.edge,true,false,false,false,true);
      if (!(process.platform === 'darwin' && a.dragCompleted === true)) {
        await service.native.call('file-drag-cancel');
      }
      return service.staging.share(a.id,a.files,false);
    },
    'stage-start':a=>{if(!service.staging.rows.has(a.id))throw Error('暂存文件不存在');service.staging.start(a.id).catch(e=>service.log(e.message));return {message:'接收请求已提交'};},
    'stage-ready':a=>service.staging.ready(a.id),
    'stage-hide':a=>service.staging.hide(a.id),
    'stage-finish-move':a=>service.staging.finishMove(a.id),
    'stage-copy-original':async a=>{
      if(!nativeVideoSurface)throw Error('仅限本机');
      const item=service.staging.sent.get(a.id);
      if(!item?.rootLocation)throw Error('源文件已删除或分享已结束');
      const {cp,lstat}=await import('node:fs/promises');
      try{await lstat(a.destination);throw Error('目标文件已存在');}
      catch(error){if(error.code!=='ENOENT')throw error;}
      await cp(item.rootLocation,a.destination,{recursive:true,force:false,errorOnExist:true});
      return {};
    },
    'stage-path':a=>{
      if(!nativeVideoSurface)throw Error('仅限本机');
      if(!a.sending)return service.staging.ready(a.id);
      const item=service.staging.sent.get(a.id);
      if(!item?.rootLocation)throw Error('源文件已删除或分享已结束');
      return {path:item.rootLocation};
    },
    'stage-thumbnail':async a=>{
      if (!nativeVideoSurface) throw Error('仅限本机');
      const item = a.sending ? service.staging.sent.get(a.id) : await service.staging.ready(a.id);
      if (!item || item.type !== 'file' || !/\.(png|jpe?g|webp)$/i.test(item.name)) return {};
      return {path:a.sending ? item.rootLocation : item.path};
    },
    'stage-remove':a=>service.staging.remove(a.id,a.expected),
    'clipboard-upload':()=>service.clipboardSync.uploadNow(),
    'clipboard-download':()=>service.clipboardSync.downloadNow(),
    'clipboard-copy':a=>service.clipboardSync.copy(a.id),
    'group-permissions': () => groupPermissions(service),
    'permission-guide-open': a => openPermissionGuide(service, a.id, a.permission),
    'permission-toggle': a => togglePermission(service, a.id, a.permission, a.enabled),
    'permission-guide-enable': a => enablePermissionGuide(service, a.requestId),
    'adb-forget': a => adb.forget(a.id),
    'adb-authorization-dismiss': a => adb.dismissAuthorization(a.requestId),
    'mouse-feel-check': a => checkMousePermission(service,a.id),
    'mouse-feel-save': a => service.configure(()=>saveMouseFeel(service,a.devices)),
    settings: a => service.settings(a),
    'layout-place':a=>service.configure(()=>applySettings(service,{layoutPositions:editLayoutPositions(service,a)})),
    'layout-remove':a=>service.configure(()=>applySettings(service,{layoutPositions:editLayoutPositions(service,{id:a.id,remove:true})})),
    'device-remove': a => service.group.remove(a.id),
    'external-add-start': () => service.externals.addStart(),
    'external-add-status': a => service.externals.addStatus(a.requestId),
    'external-add-finish': a => service.externals.addFinish(a.requestId, a.name),
    'external-add-cancel': a => service.externals.addCancel(a.requestId),
    'external-remove': a => service.externals.remove(a.id),
    'stop-inbound': () => service.stopInbound(),
    'adb-devices': () => adb.devices(),
    'adb-group': () => adb.groupDevices(),
    'adb-authorize': a => adb.authorize(a),
    'adb-match': a => adb.match(a.id),
    'adb-guide-open': a => service.adbGuide.open(a.id),
    'adb-local-devices': () => adb.localDevices(),
    'adb-local-authorize': a => adb.authorizeLocal(a.serial),
    'adb-connect': async a => { const match=await adb.match(a.id);if(!match.connected)throw Error(match.message);return adb.authorize({id:a.id,serial:match.serial}); },
    'feature-prepare': a => service.access.prepare(a.id,a.feature ?? a.permissions,a.capture === true),
    'group-hid-status': () => service.inputTransport.groupHid(),
    'group-hid-enable': a => service.configure(() => service.inputTransport.setGroupEnabled(a.enabled)),
    'group-hid-master-open': () => service.inputTransport.openMasterBluetooth(),
    'group-hid-guide-open': a => service.inputTransport.guideTarget(a.id),
    'group-hid-guide-finish': a => service.inputTransport.finishGuide(a.requestId, a.cancel === true),
    'group-hid-guide-connect': a => service.inputTransport.connectGuide(a.requestId),
    'group-hid-toggle': a => service.configure(() => {
      if (!a.id || a.id === service.config.id || service.inputTransport.record(a.id).external || typeof a.enabled !== 'boolean')
        throw Error('请选择有效的组内设备');
      return service.inputTransport.save(a.id, { preference:a.enabled ? 'auto_bt_first' : 'network_only', keepSession:true });
    }),
    'group-hid-prepare': a => service.configure(() => service.inputTransport.preparePairing(a.id)),
    'group-hid-pair': a => service.inputTransport.requestPairing(a.id, a.confirm === true),
    'input-transport-status': () => service.inputTransport.refresh(),
    'input-transport-start': () => service.inputTransport.advertise(),
    'input-transport-save': a => service.configure(() => service.inputTransport.save(a.id,{ ...a, systemPairing:false, keepSession:false })),
    'access-request': a => service.access.request(a.id,a.permissions),
    'access-status': a => service.access.status(a.requestId),
    'access-complete': a => service.access.complete(a.requestId),
    'access-cancel': a => (a.requestId || service.access.notice?.id===a.id || service.controlIntent?.id===a.id) ? service.access.cancel(a.requestId) : {},
    'adb-guide-status': a => service.adbGuide.status(a.requestId),
    'adb-guide-complete': a => service.adbGuide.complete(a.requestId),
    'adb-guide-cancel': a => (a.requestId || service.adbGuide.notice?.id === a.id || service.controlIntent?.id === a.id) ? service.adbGuide.cancel(a.requestId) : {},
    'fallback-dismiss': () => { service.fallbackNotice = null; service.edge.reset(); },
    'consent-decide': a => service.decideConsent(a),
    'consent-revoke': a => service.revokeConsent(a.id),
    'consent-set': a => service.setConsent(a.id,a.permissions),
    'permission-dismiss': a => { if (!a?.requestId || service.permissionNotice?.requestId === a.requestId) service.permissionNotice = null; },
    pairing: a => {
      const info = { ...service.pairing.show(), groupId: service.group.data.id, groupEstablished: service.group.established };
      if (a.reveal) {
        if (!service.pairing.invite.qr) {
          const qr = qrcode(0, 'M');
          qr.addData('lanlink://pair?v=2&code=' + info.code + '&id=' + info.id); qr.make(); service.pairing.invite.qr = qr.createDataURL(5, 20);
        }
        info.qr = service.pairing.invite.qr;
      }
      return info;
    },
    'pairing-stop': () => service.pairing.hide(),
    join: async a => {
      const previousGroup = service.group.data.id;
      if (a.expectedGroup && a.expectedGroup !== previousGroup) throw Error('组已发生变化，请重新打开添加设备');
      const result = a.code !== undefined ? await service.pairing.join(a.code, a.id, a.dissolveCurrentGroup === true, a.host) : { token: a.token };
      parseToken(result.token);
      if (service.group.data.id !== previousGroup) throw Error('组已发生变化，请重新配对');
      if (result.group?.id === previousGroup) { if (result.host) service.connect(result.host, result.port); return { alreadyInGroup: true }; }
      if (result.group) { const check = new Group({ ...service, config: structuredClone(service.config) }); check.adopt(result.group, result.token); }
      if (service.group.established) {
        if (a.dissolveCurrentGroup !== true) throw Error('组已发生变化，请重新配对以合并设备组');
        service.config.pendingGroupJoin = { previousGroup, ...result }; await saveConfig(service.dir, service.config);
        await service.group.dissolve();
      }
      await applyPairingResult(service, result);
    },
    connect: a => service.connect(a.host, Number(a.port || 45831)),
    control: a => service.switchTo(a.id, a.edge || 'right', !!a.capture, a.newSession === true, a.fallbackAccepted === true, a.screen === true),
    release: a => !a?.id || service.active === a.id || service.controlIntent?.id === a.id ? service.returnLocal() : {},
    stop: () => { setTimeout(() => service.emit('stop'), 50); },
    input: a => { if (service.active !== a.id) throw new Error('请先开始控制'); if(service.activeSession?.transport==='bluetooth')throw Error('此会话使用蓝牙键鼠，请使用本机键鼠'); return service.getPeer(a.id).request('input', a.input); },
    text: a => { if (service.active !== a.id) throw new Error('请先开始控制'); if(service.activeSession?.transport==='bluetooth')throw Error('此会话使用蓝牙键鼠，请使用本机键鼠'); return service.getPeer(a.id).request('text', { text: a.text }); },
    screen: a => service.screenFrom(a.id),
    'stream-open': a => service.openStream(a.id, a.jpegOnly === true, nativeVideoSurface ? a.surface : undefined, nativeVideoSurface && a.audio === true, nativeVideoSurface ? {metal:a.metal===true,hevc:a.hevc===true,hz:a.hz,localCursor:a.localCursor===true} : undefined),
    'stream-next': a => service.videoViewer.next(a.id, nativeVideoSurface ? a.decodeUs : undefined),
    'stream-close': a => service.closeStream(a.id),
    'remote-dock': a => service.reserveRemoteDock(a),
    'remote-display': a => {
      const {operation, enabled} = a;
      if (!['status', 'wake', 'set', 'lock', 'volume-up', 'volume-down', 'panel', 'shake', 'keep-bright'].includes(operation) || ['set','keep-bright'].includes(operation) && typeof enabled !== 'boolean')
        throw new Error('无效的屏幕操作');
      const peer = service.getPeer(a.id);
      if (peer.info?.capabilities?.remoteDisplay !== 1) {
        if (operation === 'status') return {};
        throw new Error('请升级被控端 LanLink');
      }
      if (operation !== 'status' && service.active !== a.id) throw new Error('请先开始桌面控制');
      if(operation==='shake'){
        return peer.request('remote-display',{operation},2000).then(result=>
          result?.emulator===true ? adb.shakeEmulator(a.id,peer) : result);
      }
      return peer.request('remote-display', ['set','keep-bright'].includes(operation) ? {operation, enabled} : {operation}, 2000)
        .then(async state => {
          if(state?.tools && state.emulator && service.active===a.id)
            return {...state,shakeSupported:await adb.supportsShake(a.id,peer)};
          return state;
        });
    },
    paste: a => service.pasteTo(a.id),
    clipboard: async a => {
      await service.native.call('clipboardSet', { text: String(a.text || '').slice(0, 1000000) });
      return service.snapshotClipboard(true,true);
    },
    receive: () => { if (!service.clipboard) throw new Error('没有共享内容'); return service.materialize(service.clipboard); },
    shutdown: async a => {await service.access.requireFeature(a.id,'shutdown');return service.getPeer(a.id).request('shutdown');},
    'cancel-shutdown': a => a.id ? service.getPeer(a.id).request('cancelShutdown') : service.cancelShutdown(),
  };
  return async (method, args = {}) => {
    if (!Object.hasOwn(actions, method)) throw new Error('接口不存在');
    if (!args || typeof args !== 'object' || Array.isArray(args) || JSON.stringify(args).length > 2 * 1024 * 1024) throw new Error('请求数据无效或过大');
    return await actions[method](args) ?? {};
  };
}

// Both pairing directions use the same persisted group transition.
export async function applyPairingResult(service, result) {
  const secret = parseToken(result.token);
  const check = new Group({ ...service, config: structuredClone(service.config) });
  if (result.group) check.adopt(result.group, result.token);
  service.group.rememberMigrations(result.migrations);
  if (result.migrations && service.group.established) {
    service.config.pendingGroupMerge = { group: result.group, token: result.token };
    await saveConfig(service.dir, service.config);
    const updates = result.migrations[service.group.data.id] || [];
    await Promise.allSettled([...service.peers.values()].map(p => {
      const box = updates.find(b => b.to === p.remote.id);
      return box ? p.request('group-update', { box }, 1500) : Promise.resolve();
    }));
    service.pairing.hide(); service.group.adopt(result.group, result.token);
    for (const id of service.group.data.removed) service.group.forget(id);
    delete service.config.pendingGroupMerge;
    await saveConfig(service.dir, service.config); await service.groupChanged();
    service.group.publish(); return;
  }
  await service.returnLocal(); service.stopDiscovery?.(); service.pairing.hide();
  for (const p of service.sockets) p.close();
  service.config.knownDevices = {}; service.config.edges = {}; service.config.deviceGrants = {}; service.consent.reset(service.config.deviceGrants); service.permissionNotice = null; service.secret = secret; service.config.token = result.token.trim(); if (result.group) service.group.adopt(result.group, result.token); else { service.config.group = { id: (await import('./identity.js')).accountId(result.token), revision: 0, members: {}, removed: [], history: [], anchors: {} }; service.group.data = service.config.group; service.group.data.members[service.config.id] = service.group.own; service.group.refreshBoxes(); } service.offers.clear(); service.clipboard = null;service.clipboardSync.clear();
  delete service.config.pendingGroupJoin;delete service.config.layout;delete service.config.masterSelection;service.config.master=false;await initializeMaster(service);await initializeLayout(service);await saveConfig(service.dir, service.config);
  if (!service.options.noDiscovery) service.stopDiscovery = startDiscovery(service.identity(), secret, service.port,
    (b, host) => { if (service.config.id < b.id && !service.peers.has(b.id)) service.connect(host, b.port); }, e => service.log(e.message));
  if (result.host) service.connect(result.host, result.port);
}
