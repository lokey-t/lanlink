import { randomUUID } from 'node:crypto';

import {standardKeys,peerAllows,labels,grantPatch} from './permission-policy.js';
export const permissionNames = standardKeys;
// Callers must authenticate group membership before consulting this policy.
// New group peers are trusted by default; saved local restrictions take precedence.
export class Consent {
  constructor(grants = {}) { this.grants = grants; this.pending = new Map(); this.denied = new Map(); }
  list(now = Date.now()) {
    for (const [id, r] of this.pending) if (now >= r.expires) { this.pending.delete(id); this.denied.set(id, now + 30000); }
    for (const [id, until] of this.denied) if (now >= until) this.denied.delete(id);
    return [...this.pending.values()];
  }
  allowed(id, permission) { return peerAllows(this.grants,id,permission); }
  request(id, name, now=Date.now(), permissions=permissionNames) {
    this.list(now);
    if (permissions.length && permissions.every(key => this.allowed(id, key))) return true;
    if(this.pending.has(id))return;
    if(this.denied.has(id))throw Error('CONSENT_DENIED: 对方暂未同意，请稍后再试');
    if(this.pending.size>=8)throw Error('待确认请求过多');
    this.pending.set(id,{id,permissions:[...permissions],requestId:randomUUID(),name:String(name||'组内设备').replace(/[\x00-\x1f]/g,'').slice(0,80),expires:now+120000});
  }
  require(id, name, permission, now = Date.now()) {
    this.list(now);
    if (!this.allowed(id, permission)) throw new Error('CONSENT_DENIED: 此设备未被允许使用' + labels[permission] + '，请在被控设备修改设备授权');
  }
  decision(id, requestId, accepted, permissions, now = Date.now()) {
    this.list(now);
    const request = this.pending.get(id);
    if (!request || request.requestId !== requestId) throw new Error('请求已结束，请让对方重新发起');
    this.pending.delete(id);
    if (!accepted) { this.denied.set(id, now + 120000); return; }
    return Object.fromEntries(request.permissions.map(k => [k, permissions?.[k] === true]));
  }
  decide(id,requestId,accepted,permissions,now) {
    const changes=this.decision(id,requestId,accepted,permissions,now);
    if(changes)this.grants[id]=grantPatch(this.grants,id,changes);
  }
  disconnect(id) { this.pending.delete(id); }
  reset(grants = {}) { this.grants = grants; this.pending.clear(); this.denied.clear(); }
}
