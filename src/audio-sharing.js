import { saveConfig, commitConfig } from './identity.js';
import { serveAudio, playAudio, audioAvailable, probeVirtualInput } from './stream-audio.js';

const kinds = ['mic', 'out'];
const valid = x => typeof x === 'string' && /^[a-zA-Z0-9_-]{1,80}$/.test(x);
const grants = ['manage', 'listen', 'microphone'];
// The owner of a bubble is the only writer. "follow" is resolved at use time,
// never replaced with the identity of today's controller.
export class AudioSharing {
  constructor(service, io = {serveAudio,playAudio,audioAvailable,saveConfig,commitConfig,probeVirtualInput}) {
    this.s = service; this.io = io;
    this.hosts = new Map(); this.players = new Map();
    this.sent = new WeakMap(); this.remote = new WeakMap();
    this.closed = false;
    this.onceMic = new WeakSet();
    this.manageRequests = new WeakMap();
  }
  get me() { return this.s.config.id; }
  get controller() {
    const o = this.s.owner;
    return o && !o.pointer && o.screen===true && o.until > Date.now() && this.s.peers.has(o.id) ? o.id : '';
  }
  get config() {
    const c = this.s.config.audioSharing;
    return c?.group === this.s.group.data.id && c ? c : {group:this.s.group.data.id,rev:0,grants:{}};
  }
  local() {
    const controller = this.controller, c = this.config, profile = c[controller ? 'remote':'daily'];
    const target = k => {
      const value = profile?.[k] || (controller ? 'follow':this.me);
      return value === 'follow' ? controller : value;
    };
    return {mic:target('mic'),out:target('out'),controller,rev:c.rev,virtual:this.io.probeVirtualInput ? !!this.virtual : this.io.audioAvailable(),
      capture:this.io.audioAvailable() && !this.s.native.disabled};
  }
  grant(id, key) {
    return this.config.grants?.[id]?.[key] === true ||
      key==='microphone' && this.onceMic.has(this.s.peers.get(id));
  }
  state() {
    const me = this.local();
    const rows = [{id:this.me,name:this.s.config.name,...me,local:true,ready:true}];
    for (const [id,p] of this.s.peers) {
      const r = this.remote.get(p);
      rows.push({id,name:p.info?.name || id,ready:!!r,...r,micSharing:this.canSend(p,"mic"),
        manageRequested:this.manageRequests.get(p)>Date.now() && !this.grant(id,'manage'),
        ...Object.fromEntries(grants.map(g=>[g,this.grant(id,g)]))});
    }
    for (const row of rows) {
      if (!row.ready) continue;
      for (const k of kinds) {
        const dest = rows.find(d=>d.id===row[k]);
        let status = '';
        if (!dest) status = '等待上线';
        else if (!dest.ready) status = '对端未支持';
        else if (dest !== row) {
          if (k==='out' && dest.out!==dest.id) status='防回声暂停';
          else if (k==='mic' && !row.virtual) status='缺少虚拟输入';
          else if (k==='out' && !row.capture) status='采集不可用';
          else if (row.local) {
            if (k==='mic' && !dest.allowMic || k==='out' && !dest.accept) status='待对端授权';
            else if (k==='mic' && !this.players.get('mic:'+dest.id)?.live) status='检查虚拟输入';
            else if (k==='out' && !dest.playing) status='连接中';
            else if (k==='out') status='同步播放';
          } else if (dest.local) {
            if (k==='mic' && !row.microphone || k==='out' && !this.accept(row.id)) status='待本机授权';
            else if (k==='out' && !this.players.get('out:'+row.id)?.live) status='连接中';
            else if (k==='mic' && !row.recording) status='检查虚拟输入';
          }
        }
        row[k+'Status']=status;
      }
    }
    return rows;
  }
  accept(id) {
    // Loopback includes incoming audio. Do not relay it again.
    return this.local().out===this.me && (this.grant(id,'listen') ||
      !!this.s.videoViewer.sessions.get(id) && this.s.active===id);
  }
  async change(a, peer) {
    if (!peer && a.owner !== this.me) {
      const p = this.s.getPeer(a.owner);
      if (!this.remote.has(p)) throw Error('对端未支持音频共享');
      return p.request('audio-route',a);
    }
    return this.s.configure(async()=>{
      if (peer && !this.s.currentPeer(peer)) throw Error('设备连接已结束');
      const before=this.config, c=structuredClone(before), controller=this.controller;
      let temporaryPeer;
      if (a.owner !== this.me) throw Error('音频设备不匹配');
      if (peer && a.grant !== undefined) throw Error('请在本机设置音频授权');
      if (!peer && grants.includes(a.grant)) {
        this.s.getPeer(a.target);
        if (!valid(a.target) || typeof a.enabled!=='boolean') throw Error('授权无效');
        if(a.grant==='microphone')temporaryPeer=this.s.getPeer(a.target);
        c.grants[a.target]={...c.grants[a.target],[a.grant]:a.enabled && !(temporaryPeer && a.once===true)};
      } else {
        if (a.rev!==c.rev || a.controller!==controller) throw Error('配置已变化，请重新操作');
        if (![...kinds,'both'].includes(a.kind) || !valid(a.target)) throw Error('音频目标无效');
        if (peer && !this.grant(peer.remote.id,'manage')) {
          // Only the owner can approve. Never queue the attempted route for replay.
          this.manageRequests.set(peer,Date.now()+120000);
          this.s.emit('change');
          throw Error(`请在「${this.s.config.name}」打开音频共享，点击「${peer.info?.name || '请求设备'}」旁的“允许管理本机音频”，再重试。`);
        }
        const key=controller?'remote':'daily';
        const dest=a.target==='follow'?controller:a.target;
        if (!dest) throw Error('远程桌面未开启');
        if(dest!==this.me){
          const info=this.remote.get(this.s.getPeer(dest));
          if(!info)throw Error('对端未支持音频共享');
          if(a.kind!=='out' && !this.local().virtual && a.target!=='follow')throw Error('缺少虚拟输入');
        }
        c[key] ||= {};
        for(const k of kinds) if(a.kind==='both'||a.kind===k)c[key][k]=a.target;
      }
      c.rev++;
      await (this.io.commitConfig || commitConfig)(this.s.dir,this.s.config,()=>{
        if(this.config.group!==c.group || this.config.rev!==before.rev || controller!==this.controller ||
            (peer && !this.s.currentPeer(peer)))throw Error('配置已变化，请重新操作');
        return {audioSharing:c};
      });
      if (a.grant==='manage') this.manageRequests.delete(this.s.peers.get(a.target));
      if(temporaryPeer){
        if(a.enabled && a.once===true)this.onceMic.add(temporaryPeer);
        else this.onceMic.delete(temporaryPeer);
      }
      this.tick();this.s.emit('change');
      return {message:'音频设置已保存'};
    });
  }
  receive(p,m) {
    const d=m.route;
    if (!this.s.currentPeer(p) || !valid(d?.mic) || !valid(d.out) ||
        !(d.controller==='' || valid(d.controller)) || !Number.isSafeInteger(d.rev)) return;
    const r={mic:d.mic,out:d.out,rev:d.rev,controller:d.controller};
    if(typeof d.canManage==='boolean') r.canManage=d.canManage;
    for(const key of ['capture','virtual','allowMic','accept','playing','recording']) r[key]=d[key]===true;
    for(const k of kinds){
      const h=d[k+'Host'];
      if(h && Number.isInteger(h.port) && h.port>0 && h.port<=65535 && typeof h.key==='string' && /^[a-f0-9]{64}$/.test(h.key))
        Object.defineProperty(r,k+'Host',{value:{port:h.port,key:h.key,protocol:1}});
    }
    this.remote.set(p,r); this.schedule();
  }
  schedule(){
    if(this.queued||this.closed)return;
    this.queued=true; queueMicrotask(()=>{this.queued=false;this.tick();});
  }
  canSend(p,k){
    if(this.closed || !this.s.currentPeer(p) || this.s.group.excluded(p.remote.id))return false;
    const r=this.remote.get(p), id=p.remote.id, l=this.local();
    if(!r||!l.capture)return false;
    if(k==='mic')return r.virtual && r.mic===this.me && this.grant(id,'microphone');
    return l.out===id && r.out===id && r.accept;
  }
  start(p,k,key){
    const entry={p};this.hosts.set(key,entry);
    const check=()=>{if(this.hosts.get(key)!==entry||!this.canSend(p,k))throw Error('共享已结束');};
    this.io.serveAudio(this.s.options.host||'0.0.0.0',check,k).then(host=>{
      if(this.hosts.get(key)!==entry || !this.canSend(p,k)){host.close();if(this.hosts.get(key)===entry)this.hosts.delete(key);return;}
      entry.host=host; this.schedule();
    }).catch(()=>{if(this.hosts.get(key)===entry)this.hosts.delete(key);});
  }
  tick(){
    if(this.closed)return;
    if(this.s.peers.size && this.io.probeVirtualInput && this.io.audioAvailable() && this.s.native.disabled===false && Date.now() > (this.nextProbe||0)){
      this.nextProbe=Date.now()+60000;
      this.io.probeVirtualInput().then(ready=>{this.virtual=ready;this.schedule();}).catch(()=>{});
    }
    const c=this.config;
    let cleaned=false;
    for(const id of Object.keys(c.grants))if(this.s.group.excluded(id)){delete c.grants[id];cleaned=true;}
    for(const profile of [c.daily,c.remote])for(const k of kinds)
      if(profile?.[k] && profile[k]!=='follow' && this.s.group.excluded(profile[k])){delete profile[k];cleaned=true;}
    if(cleaned){c.rev++;this.io.saveConfig(this.s.dir,this.s.config).catch(()=>this.s.log('音频设置存储失败'));}
    const local=this.local(), keep=new Set();
    for(const [key,h] of this.hosts)if(!this.canSend(h.p,key.split(':')[0])){this.hosts.delete(key);h.host?.close();}
    for(const [id,p] of this.s.peers){
      if(!this.s.currentPeer(p))continue;
      const r=this.remote.get(p), route={...local,canManage:this.grant(id,'manage'),allowMic:this.grant(id,'microphone'),accept:this.accept(id)};
      for(const k of kinds){
        const key=k+':'+id;
        if(this.canSend(p,k)&&!this.hosts.has(key))this.start(p,k,key);
        const host=this.hosts.get(key)?.host;
        if(host)route[k+'Host']=host.info;
        const info=r?.[k+'Host'];
        if(!info || !(k==='mic' ? local.mic===id && local.virtual && r.allowMic : r.out===this.me && route.accept))continue;
        keep.add(key);
        let player=this.players.get(key);
        if(player?.p!==p||player.key!==info.key){
          player?.abort.abort();
          const current={p,key:info.key,abort:new AbortController(),live:false};
          player=current;this.players.set(key,current);
          this.io.playAudio([{host:p.socket.remoteAddress,info}],current.abort.signal,k,live=>{if(live!==current.live){current.live=live;this.schedule();}}).catch(()=>{});
        }
        route[k==='out'?'playing':'recording']=player.live;
      }
      const signature=JSON.stringify(route);
      if(signature!==this.sent.get(p))try{p.send({type:'audio-state',route});this.sent.set(p,signature);}catch{}
    }
    for(const [key,v] of this.players)if(!keep.has(key)){v.abort.abort();this.players.delete(key);}
  }
  reset(){
    for(const h of this.hosts.values())h.host?.close();
    for(const v of this.players.values())v.abort.abort();
    this.manageRequests=new WeakMap();this.onceMic=new WeakSet();this.players.clear();this.hosts.clear();this.sent=new WeakMap();this.remote=new WeakMap();
  }
  close(){this.closed=true;this.reset();}
}
