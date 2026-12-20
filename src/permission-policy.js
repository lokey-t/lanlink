// Shared contract. Regenerate the Android binding with node scripts/permission-policy.js.
export const labels = Object.freeze({
  input:'键鼠控制', screen:'屏幕查看', clipboard:'剪贴板与文件', shutdown:'远程关机',
  audio:'扬声器转发', microphone:'麦克风接管'
});
// Device-local OS and service checks. They are never remote grants or feature gates.
export const keepAliveChecks = Object.freeze([
  'enabled','foreground','notification','battery','background','recovery','boot','channel'
]);
export const desktopPlatforms = Object.freeze(['win32','darwin']);
export function keepAliveState(platform, report) {
  if(desktopPlatforms.includes(platform))return {version:1,required:false,ready:true,status:'保活已完成'};
  const checks=report?.version===1 && report.checks;
  if(platform!=='android' || !checks)return {version:1,required:true,ready:false,status:'保活状态未知'};
  const ready=keepAliveChecks.every(key=>checks[key]===true);
  const status=ready?'保活正常':checks.enabled===false?'保活未开启':'保活待完善';
  return {version:1,required:true,ready,status};
}
export const audioKeys = Object.freeze({speaker:'audio', microphone:'microphone'});
export const permissions = Object.freeze(Object.keys(labels));
export const visiblePermissions = permissions.filter(key=>key!=='microphone');
export const features = Object.freeze({
  remoteDesktop:['input','screen','audio'], screenView:['screen'], sharedMouse:['input'],
  touchpad:['input'], mouseFeel:['input'], audioSharing:['audio'],
  microphone:['microphone'], clipboard:['clipboard'], fileTransfer:['clipboard'],
  dragFiles:['input','clipboard'], shutdown:['shutdown'], externalInput:['input'], remoteTools:['input','screen']
});
export const standardKeys = permissions.filter(key=>!Object.values(audioKeys).includes(key));
export const known = key => Object.hasOwn(labels,key);
export function required(feature) {
  if(!Object.hasOwn(features,feature)) throw Error('未知功能');
  return [...features[feature]];
}
export function requirements(keys) {
  if(typeof keys==='string')return required(keys);
  if(!Array.isArray(keys)||!keys.length||keys.some(k=>!known(k)))throw Error('请选择需要的权限');
  return [...new Set(keys)];
}
export function peerAllows(grants,id,key) {
  if(!known(key))return false;
  const row=grants[id];
  if(Object.hasOwn(grants,id) && (!row || typeof row!=='object'))return false;
  if(row && Object.hasOwn(row,key))return row[key]===true;
  // Old partially populated rows denied omitted core capabilities. Do not
  // broaden them when introducing audio, or infer a microphone grant.
  return key!=='microphone' && (!row || !standardKeys.includes(key));
}
export function grantPatch(grants,id,changes) {
  const defaults=Object.fromEntries(standardKeys.map(k=>[k,peerAllows(grants,id,k)]));
  return {...defaults,...grants[id],...changes};
}
export function migratePermissions(config,group) {
  const legacy=config.audioSharing;
  // Keep 'audio' on the wire for older desktops. Only the source grants forwarding.
  config.permissions={audio:true,microphone:true,...config.permissions};
  if(config.permissions.playback===false)config.legacyPlaybackDisabled=true;
  delete config.permissions.playback;
  const sameGroup=legacy?.group===group && legacy.grants;
  for(const [id,old] of Object.entries(sameGroup || {})){
    const patch={};
    for(const [oldKey,key] of Object.entries({manage:'audio',listen:'playback',microphone:'microphone'})){
      if(typeof old?.[oldKey]==='boolean' && !Object.hasOwn(config.deviceGrants[id]||{},key))patch[key]=old[oldKey];
    }
    if(Object.keys(patch).length)config.deviceGrants[id]=grantPatch(config.deviceGrants,id,patch);
  }
  if(sameGroup)delete legacy.grants;
  // Old “revoke all” wrote exactly the legacy denials. Preserve any explicit
  // audio choices and mark the migration so later selective edits stay separate.
  if(!config.permissionSchema){
    for(const row of Object.values(config.deviceGrants)){
      if(row && standardKeys.every(k=>row[k]===false)){
        for(const key of Object.values(audioKeys))if(!Object.hasOwn(row,key))row[key]=false;
      }
    }
  }
  // A previous refusal to receive sound is directional. Never convert it into
  // a refusal to send, or silently start playback on upgrade.
  for(const [id,row] of Object.entries(config.deviceGrants)){
    if(!row || !Object.hasOwn(row,'playback'))continue;
    if(row.playback===false){
      if(config.legacyPlayback?.group!==group)config.legacyPlayback={group,peers:{}};
      config.legacyPlayback.peers[id]=false;
    }
    delete row.playback;
  }
  config.permissionSchema=3;
}
export function legacyPlaybackBlocked(config,group,id){
  const decisions=config.legacyPlayback;
  const value=decisions?.group===group ? decisions.peers[id] : undefined;
  return value===false || (config.legacyPlaybackDisabled===true && value!==true);
}
export function appEnabled(service,key){
  if (key==='microphone' && service.audioSharing?.microphoneTesting===false) return false;
  return known(key) && (service.config.permissions?.[key] ?? !standardKeys.includes(key))===true;
}
export function systemReady(service,key){
  const c=service.native.capabilities;
  if(c[key]===false)return false;
  if(c.simulated && standardKeys.includes(key))return null;
  if(!standardKeys.includes(key))return c[key]!==false;
  return typeof c[key]==='boolean'?c[key]:null;
}
export function checkReport(report,keys,bluetooth=false){
  const missing=[],denied=[];
  for(const key of keys){
    const r=report?.permissions?.[key];
    if(!r||r.supported===false)missing.push(labels[key]+'（不支持或需升级）');
    else if(r.appEnabled!==true)missing.push(labels[key]+'（未就绪，请开启应用开关）');
    else if(!(bluetooth&&key==='input') && r.systemGranted!==true)missing.push(labels[key]+'（系统未就绪）');
    else if(r.peerAllowed!==true)denied.push(labels[key]);
  }
  return {missing,denied};
}
