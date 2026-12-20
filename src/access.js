import {requirements,required,checkReport,standardKeys,labels} from './permission-policy.js';
import { randomUUID } from 'node:crypto';

export function accessState(report, platform) {
  const keys = standardKeys.filter(k=>platform!=='android'||k!=='shutdown');
  if(report?.permissions?.audio)keys.push('audio');
  const permissions = Object.fromEntries(keys.map(k => [k, report?.permissions?.[k] || {}]));
  const values = Object.values(permissions).filter(p => p.supported !== false);
  const ready = values.length > 0 && values.every(p => p.appEnabled === true && p.systemGranted === true);
  const allowed = values.filter(p => p.peerAllowed === true).length;
  const inputBackend = platform === 'android' && ['adb','root','shizuku'].includes(report?.engine?.backend)
    ? report.engine.backend : undefined;
  return { status: !ready ? '未就绪' : !allowed ? '未授权' : allowed < values.length ? '有限授权' : '在线', ready, permissions, inputBackend };
}

export class Access {
  constructor(service) { this.service=service;this.notice=null;this.generation=0; }
  async read(peer, keys) {
    const report=await peer.request('permission-status',keys ? {permissions:keys} : {},4000);
    peer.bluetoothInputEnabled = report.inputTransport?.bluetoothEnabled;
    peer.access=accessState(report,peer.info?.platform);peer.accessAt=Date.now();return report;
  }
  async poll() {
    this.expire();
    if(this.polling)return;this.polling=true;
    try { await Promise.all([...this.service.peers.values()].map(async p=>{if(Date.now()-(p.accessAt||0)<3000)return;try{await this.read(p);}catch{p.access=accessState(null,p.info?.platform);p.accessAt=Date.now();}})); }
    finally {this.polling=false;}
  }
  async prepare(id, keys, capture = false) {
    const peer=this.service.getPeer(id);
    keys=requirements(keys);
    if(!keys.length)throw Error('请选择需要的权限');
    const keyboardMouse = capture && keys.length === 1 && keys[0] === 'input';
    const preference = this.service.inputTransport?.preference(id);
    const hasHid = keyboardMouse && peer.info?.capabilities?.hidCursorSession === 1 &&
      preference !== 'network_only' && this.service.inputTransport?.ready(id);
    let report = hasHid ? await this.read(peer) : null;
    const bluetooth = hasHid && report.inputTransport?.bluetoothEnabled !== false;
    if (keyboardMouse && preference === 'bluetooth_only' && !bluetooth)
      throw Error('蓝牙键鼠尚未就绪，请检查配对及通道设置');
    if(!bluetooth && keys.includes('input')) {
      try {await this.service.adbGuide.check(peer,{id,feature:true,screen:keys.includes('screen')});}
      catch(error){if(error.message.startsWith('ADB_SETUP_REQUIRED:'))return {ready:false,guide:true};throw error;}
    }
    report ||= await this.read(peer,keys);
    if(!report.permissions)throw Error('请更新被控设备的 LanLink 后重试');
    const {missing,denied}=checkReport(report,keys,bluetooth);
    if(missing.length){
      if(keys.every(k=>report.permissions[k] && report.permissions[k].supported!==false))await peer.request('permission-prepare',{permissions:keys},4000).catch(()=>{});
      throw Error('PERMISSION_REQUIRED: 请在「'+(peer.info?.name||'被控设备')+'」检查'+missing.concat(denied).join('、'));
    }
    if(denied.length && (keys.includes('audio') || keys.includes('microphone')))throw Error('CONSENT_DENIED: 请在「'+(peer.info?.name||'被控设备')+'」允许'+denied.join('、'));
    return {ready:true,allowed:keys.every(k=>report.permissions[k]?.peerAllowed===true)};
  }
  async requireFeature(id,feature) {
    const result=await this.prepare(id,feature);
    if(!result.ready || !result.allowed){
      const peer=this.service.getPeer(id);
      throw Error('CONSENT_DENIED: 请在「'+(peer.info?.name||'被控设备')+'」允许'+required(feature).map(k=>labels[k]).join('、'));
    }
  }
  async request(id, keys, intent=null) {
    this.expire();
    keys=requirements(keys);
    if(!keys.length)throw Error('请选择需要的权限');
    const p=this.service.getPeer(id),generation=this.generation;
    if(this.notice){if(this.notice.id===id)return this.notice;throw Error('请先完成当前设备的授权');}
    await p.request('permission-request',{permissions:keys},4000);
    if(generation!==this.generation || this.service.getPeer(id)!==p){if(!this.notice)p.request('permission-cancel',{},3000).catch(()=>{});throw Error('CONTROL_ENDED: 授权请求已取消');}
    this.notice={id,name:p.info?.name,keys,intent,requestId:randomUUID(),expires:Date.now()+120000};this.service.emit('change');return this.notice;
  }
  async check(peer,intent) {
    const keys=required(intent.screen?'remoteDesktop':intent.touchpad?'touchpad':'sharedMouse');
    const generation=this.generation,report=await this.read(peer,keys);
    if(generation!==this.generation)throw Error('CONTROL_ENDED: 请求已取消');
    // Older peers still enforce their own prepare/acquire permissions.
    if(!report.permissions){if(intent.screen)throw Error('PERMISSION_REQUIRED: 请升级被控设备以检查扬声器转发权限');if(intent.transport==='bluetooth')throw Error('蓝牙键鼠授权状态未知');return;}
    if(intent.transport==='bluetooth' && report.inputTransport?.bluetoothEnabled===false)throw Error('BLUETOOTH_NOT_READY: 对方已停用蓝牙键鼠');
    const {missing,denied}=checkReport(report,keys,intent.transport==='bluetooth');
    if(missing.length){
      if(keys.every(k=>report.permissions[k] && report.permissions[k].supported!==false))await peer.request('permission-prepare',{permissions:keys},4000).catch(()=>{});
      throw Error('PERMISSION_REQUIRED: 请在「'+(peer.info?.name||'被控设备')+'」检查'+missing.concat(denied).join('、'));
    }
    if(intent.screen || report.permissions.input?.peerAllowed===false){
      if(denied.length)throw Error('CONSENT_DENIED: 请在「'+(peer.info?.name||'被控设备')+'」允许'+denied.join('、'));
    }
    if(keys.every(k=>report.permissions[k]?.peerAllowed===true))return;
    if(this.notice?.id===intent.id)throw Error('CONSENT_PENDING: 请在被控设备允许本设备控制');
    if(Object.entries(report.permissions).some(([key,p])=>standardKeys.includes(key) && key!=='clipboard' && p.peerAllowed===true))throw Error('CONSENT_DENIED: 此功能尚未获授权，请点击发起授权');
    await this.request(intent.id,keys,intent);
    throw Error('CONSENT_PENDING: 请在被控设备允许本设备控制');
  }
  async status(requestId) {
    const n=this.notice;if(!n || n.requestId!==requestId)return {ended:true};
    if(this.expire())return {ready:false,ended:true,message:'授权请求已过期，请重新发起'};
    const p=this.service.peers.get(n.id);if(!p || p.closed)return {ready:false,message:'设备已离线，等待重新连接'};
    let report;try{report=await this.read(p);}catch(error){if(this.expire())return {ready:false,ended:true,message:'授权请求已过期，请重新发起'};return {ready:false,message:p.closed?'设备已离线，等待重新连接':'暂时无法读取授权状态，正在重试'};}if(this.notice!==n)return {ended:true};
    if(this.expire())return {ready:false,ended:true,message:'授权请求已过期，请重新发起'};
    const check=checkReport(report,n.keys);const ready=!check.missing.length&&!check.denied.length;
    const decided=report.requestPending===false && Object.entries(report.permissions||{}).some(([key,p])=>key!=='clipboard' && typeof p.peerAllowed==='boolean');
    const ended=!ready && (report.requestRejected===true || decided);
    if(ended)this.cancel(requestId);
    return {ready,ended,message:ready?'授权已完成':ended?'对方未允许所需权限，请重新发起':'请在被控设备允许本设备控制'};
  }
  expire(){if(this.notice && Date.now()>=this.notice.expires){this.cancel(this.notice.requestId);return true;}return false;}
  async complete(requestId) {
    const n=this.notice,s=await this.status(requestId);
    if(!n || this.notice!==n || !s.ready)throw Error('授权尚未完成');
    this.notice=null;this.service.emit('change');return n.intent || {};
  }
  cancel(requestId) {if(!requestId || this.notice?.requestId===requestId){const id=this.notice?.id;this.generation++;this.notice=null;if(id)this.service.peers.get(id)?.request('permission-cancel',{},3000).catch(()=>{});if(id && this.service.controlIntent?.id===id)this.service.controlIntent.cancelled=true;if(id && this.service.active===id)this.service.returnLocal().catch(()=>{});this.service.edge.waitForLeave();this.service.emit('change');}return {};}
}
