import {appEnabled, audioKeys, required, systemReady, legacyPlaybackBlocked} from './permission-policy.js';
import { commitConfig, saveConfig } from './identity.js';
import { serveAudio, playAudio, audioAvailable, probeVirtualInput, SpeakerMute } from './stream-audio.js';
import { AudioEngine } from './audio-engine.js';

const kinds = ['mic', 'out'];
const valid = x => typeof x === 'string' && /^[a-zA-Z0-9_-]{1,80}$/.test(x);
const grants = Object.keys(audioKeys);
const audioFeatures = {speaker:'audioSharing', microphone:'microphone'};
// The owner of a bubble is the only writer. "follow" is resolved at use time,
// never replaced with the identity of today's controller.
export class AudioSharing {
  constructor(service, io) {
    const engine = new AudioEngine();
    this.s = service;
    this.io = io ?? {audioAvailable,commitConfig,probeVirtualInput,
      mute:new SpeakerMute(()=>this.s.emit('change')),
      serveAudio:(host,authorize,kind)=>serveAudio(host,authorize,kind,undefined,engine,reason=>{
        if(reason==='permission-denied' && this.s.native.mediaChecks) {
          this.s.native.capabilities[kind==='mic'?'microphone':'audio']=false;
        }
        this.schedule();
      }),
      playAudio:(routes,signal,kind,status)=>playAudio(routes,signal,kind,status,undefined,engine)};
    this.hosts = new Map(); this.players = new Map();
    this.sent = new WeakMap(); this.remote = new WeakMap();
    this.closed = false;
    this.microphoneTesting = false;
    this.onceMic = new WeakSet();
    this.speakerRequests = new WeakMap();
  }
  // Local process only. The experiment never changes saved grants or routes.
  setMicrophoneTesting(enabled) {
    if(typeof enabled!=='boolean' || this.closed)throw Error('测试开关无效');
    if(enabled!==this.microphoneTesting){
      this.microphoneTesting=enabled;
      this.onceMic=new WeakSet();
      this.probing=null;
      this.virtual=undefined;
      this.nextProbe=0;
      this.tick();
      this.s.emit('change');
    }
    return {enabled};
  }
  get me() { return this.s.config.id; }
  get controller() {
    const o = this.s.owner;
    return o && this.grant(o.id,'speaker') && !o.pointer && o.screen===true && o.until > Date.now() && this.s.peers.has(o.id) ? o.id : '';
  }
  get config() {
    const c = this.s.config.audioSharing;
    return c?.group === this.s.group.data.id && c ? c : {group:this.s.group.data.id,rev:0};
  }
  local() {
    const controller = this.controller, c = this.config, profile = c[controller ? 'remote':'daily'];
    const target = k => {
      if(k==='mic' && !this.microphoneTesting)return this.me;
      if(k==='out' && !appEnabled(this.s,'audio'))return this.me;
      const value = profile?.[k] || (controller ? 'follow':this.me);
      return value === 'follow' ? controller : value;
    };
    return {mic:target('mic'),out:target('out'),controller,rev:c.rev,microphoneTesting:this.microphoneTesting,virtual:this.microphoneTesting && !this.s.native.disabled && this.io.audioAvailable() && (!this.io.probeVirtualInput || !!this.virtual),
      capture:this.io.audioAvailable() && !this.s.native.disabled};
  }
  microphoneGranted(id) {
    return this.s.consent.allowed(id,'microphone') || this.onceMic.has(this.s.peers.get(id));
  }
  grant(id, key) {
    return required(audioFeatures[key]).every(permission =>
      appEnabled(this.s,permission) && systemReady(this.s,permission)!==false &&
      (permission==='microphone' ? this.microphoneGranted(id) : this.s.consent.allowed(id,permission)));
  }
  globalPermissionsChanged(changes) {
    if(changes.microphone===false)this.onceMic=new WeakSet();
    this.schedule();
  }
  permissionsChanged(id,changes) {
    const peer=this.s.peers.get(id);
    if(Object.hasOwn(changes,'microphone'))this.onceMic.delete(peer);
    if(Object.hasOwn(changes,'audio'))this.speakerRequests.delete(peer);
    this.schedule();
  }
  state() {
    const me = this.local();
    const rows = [{id:this.me,name:this.s.config.name,...me,local:true,ready:true}];
    for (const [id,p] of this.s.peers) {
      const r = this.remote.get(p);
      rows.push({id,name:p.info?.name || id,ready:!!r,...r,micSharing:this.canSend(p,"mic"),
        microphoneGranted:this.microphoneTesting && this.microphoneGranted(id),
        legacyPlaybackBlocked:this.playbackBlocked(id),
        microphoneRequested:!!r?.microphoneTesting && appEnabled(this.s,'microphone') && !!r?.virtual && r.mic===this.me && !this.grant(id,'microphone') &&
          !Object.hasOwn(this.s.config.deviceGrants[id]||{},'microphone'),
        speakerRequested:this.speakerRequests.get(p)>Date.now() && !this.grant(id,'speaker'),
        ...Object.fromEntries(grants.map(g=>[g,this.grant(id,g)]))});
    }
    for (const row of rows) {
      if (!row.ready) continue;
      for (const k of kinds) {
        if(k==='mic' && !this.microphoneTesting)continue;
        const dest = rows.find(d=>d.id===row[k]);
        let status = '';
        if (!dest) status = '等待上线';
        else if (!dest.ready) status = '对端未支持';
        else if (dest !== row) {
          if (k==='out' && dest.out!==dest.id) status='防回声暂停';
          else if (k==='mic' && !dest.microphoneTesting) status='对端未开启麦克风测试';
          else if (k==='mic' && !row.virtual) status='LanLink 虚拟麦克风未就绪';
          else if (k==='out' && !row.capture) status='采集不可用';
          else if (row.local) {
            if (k==='out' && !dest.speaker) status='本机未允许扬声器转发';
            else if (k==='mic' && !dest.allowMic) status='待对端允许麦克风接管';
            else if (k==='out' && !dest.accept) status='对端暂停播放';
            else if (k==='mic' && !this.players.get('mic:'+dest.id)?.live) status='正在连接麦克风';
            else if (k==='out' && !dest.playing) status='连接中';
            else if (k==='out') status=this.io.mute?.failed?'本机静音失败':this.io.mute?.muted?'已转发':'正在切换播放设备';
          } else if (dest.local) {
            if (k==='mic' && !row.microphone) status='待本机允许麦克风接管';
            else if (k==='out' && row.canForward===false) status='对端未允许扬声器转发';
            else if (k==='out' && this.playbackBlocked(row.id)) status='旧版播放限制';
            else if (k==='out' && !this.players.get('out:'+row.id)?.live) status='连接中';
            else if (k==='out' && this.players.get('out:'+row.id)?.silent) status='未收到媒体声音';
            else if (k==='mic' && !row.recording) status='正在连接麦克风';
          }
        }
        row[k+'Status']=status;
      }
    }
    return rows;
  }
  playbackBlocked(id) {
    return legacyPlaybackBlocked(this.s.config,this.s.group.data.id,id);
  }
  accept(id) {
    // Loopback includes incoming audio. Do not relay it again.
    return this.local().out===this.me && !this.playbackBlocked(id);
  }
  async change(a, peer) {
    const mic=a.kind==='mic' || a.kind==='both' || a.grant==='microphone';
    const session=this.onceMic;
    const checkSession=()=>{
      if(mic && (!this.microphoneTesting || this.onceMic!==session))throw Error('请先在本机开发者选项中开启麦克风测试');
    };
    checkSession();
    if (a.grant==='restorePlayback' && !peer && a.owner===this.me && a.enabled===true) {
      const target=this.s.getPeer(a.target);
      return this.s.configure(async()=>{
        if(!this.s.currentPeer(target)||!this.playbackBlocked(a.target))throw Error('旧版播放限制已变化');
        const group=this.s.group.data.id;
        await commitConfig(this.s.dir,this.s.config,c=>{
          const prior=c.legacyPlayback?.group===group ? c.legacyPlayback.peers : {};
          return {legacyPlayback:{group,peers:{...prior,[a.target]:true}}};
        });
        this.tick();this.s.emit('change');
        return {message:'已解除此设备的旧版播放限制'};
      });
    }
    if(!peer && grants.includes(a.grant)){
      if(a.owner!==this.me || !valid(a.target) || typeof a.enabled!=='boolean')throw Error('授权无效');
      const target=this.s.getPeer(a.target);
      const once=a.grant==='microphone' && a.enabled && a.once===true;
      await this.s.setConsent(a.target,{[audioKeys[a.grant]]:a.enabled&&!once});
      if(once && this.onceMic===session && this.s.currentPeer(target))this.onceMic.add(target);
      this.tick();this.s.emit('change');
      return {message:'音频设置已保存'};
    }
    if (!peer && a.owner !== this.me) {
      const p = this.s.getPeer(a.owner);
      if (!this.remote.has(p)) throw Error('对端未支持音频共享');
      return p.request('audio-route',a);
    }
    return this.s.configure(async()=>{
      checkSession();
      if (peer && !this.s.currentPeer(peer)) throw Error('设备连接已结束');
      if (mic && peer && !this.remote.get(peer)?.microphoneTesting) throw Error('对端未开启麦克风测试');
      const before=this.config, c=structuredClone(before), controller=this.controller;
      if (a.owner !== this.me) throw Error('音频设备不匹配');
      if (peer && a.grant !== undefined) throw Error('请在本机设置音频授权');
      {
        if (a.rev!==c.rev || a.controller!==controller) throw Error('配置已变化，请重新操作');
        if (![...kinds,'both'].includes(a.kind) || !valid(a.target)) throw Error('音频目标无效');
        const key=controller?'remote':'daily';
        const dest=a.target==='follow'?controller:a.target;
        if (!dest) throw Error('远程桌面未开启');
        if (a.kind!=='mic' && dest!==this.me && !appEnabled(this.s,'audio'))
          throw Error('PERMISSION_REQUIRED: 请在「'+this.s.config.name+'」开启扬声器转发');
        if (a.kind!=='mic' && peer && !this.grant(peer.remote.id,'speaker')) {
          // Only the owner can approve. Never queue the attempted route for replay.
          this.speakerRequests.set(peer,Date.now()+120000);
          this.s.emit('change');
          throw Error(`请在「${this.s.config.name}」打开音频共享，点击「${peer.info?.name || '请求设备'}」旁的“扬声器转发”，再重试。`);
        }
        if(dest!==this.me){
          if(a.kind!=='mic' && !this.grant(dest,'speaker'))
            throw Error('请在「'+this.s.config.name+'」允许向「'+this.s.getPeer(dest).info.name+'」扬声器转发');
          const info=this.remote.get(this.s.getPeer(dest));
          if(!info)throw Error('对端未支持音频共享');
          if(mic && !info.microphoneTesting)throw Error('对端未开启麦克风测试');
          if(a.kind!=='out' && !this.local().virtual && a.target!=='follow')
            throw Error('请在「'+this.s.config.name+'」安装并启用 LanLink 虚拟麦克风');
        }
        c[key] ||= {};
        for(const k of kinds) if(a.kind==='both'||a.kind===k)c[key][k]=a.target;
      }
      c.rev++;
      await (this.io.commitConfig || commitConfig)(this.s.dir,this.s.config,()=>{
        checkSession();
        if(this.config.group!==c.group || this.config.rev!==before.rev || controller!==this.controller ||
            (peer && !this.s.currentPeer(peer)))throw Error('配置已变化，请重新操作');
        return {audioSharing:c};
      });
      this.tick();this.s.emit('change');
      return {message:'音频设置已保存'};
    });
  }
  receive(p,m) {
    const d=m.route;
    if (!this.s.currentPeer(p) || !valid(d?.mic) || !valid(d.out) ||
        !(d.controller==='' || valid(d.controller)) || !Number.isSafeInteger(d.rev)) return;
    const r={mic:d.mic,out:d.out,rev:d.rev,controller:d.controller};
    for(const key of ['microphoneTesting','capture','virtual','canForward','allowMic','accept','playing','recording']) r[key]=d[key]===true;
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
    if(k==='mic')return r.microphoneTesting && r.virtual && r.mic===this.me && this.grant(id,'microphone');
    return this.grant(id,'speaker') && l.out===id && r.out===id && r.accept;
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
    if(this.microphoneTesting && this.io.probeVirtualInput && this.io.audioAvailable() && this.s.native.disabled===false &&
       !this.probing && Date.now() > (this.nextProbe||0) && (this.s.peers.size || this.virtual===undefined)){
      const probe=this.probing={};
      this.io.probeVirtualInput().catch(()=>false).then(ready=>{
        if(this.probing!==probe)return;
        this.probing=null;
        this.nextProbe=Date.now()+(this.local().mic===this.me ? 60000 : 10000);
        if (this.closed || this.virtual===ready) return;
        this.virtual=ready;
        this.schedule();
        this.s.emit('change');
      });
    }
    const c=this.config;
    let cleaned=false;
    for(const profile of [c.daily,c.remote])for(const k of kinds)
      if(profile?.[k] && profile[k]!=='follow' && this.s.group.excluded(profile[k])){delete profile[k];cleaned=true;}
    if(cleaned){c.rev++;(this.io.saveConfig||saveConfig)(this.s.dir,this.s.config).catch(()=>this.s.log('音频设置存储失败'));}
    const local=this.local(), keep=new Set();
    for(const [key,h] of this.hosts)if(!this.canSend(h.p,key.split(':')[0])){this.hosts.delete(key);h.host?.close();}
    for(const [id,p] of this.s.peers){
      if(!this.s.currentPeer(p))continue;
      const r=this.remote.get(p), route={...local,canForward:this.grant(id,'speaker'),allowMic:this.grant(id,'microphone'),accept:this.accept(id)};
      for(const k of kinds){
        const key=k+':'+id;
        if(this.canSend(p,k)&&!this.hosts.has(key))this.start(p,k,key);
        const host=this.hosts.get(key)?.host;
        if(host)route[k+'Host']=host.info;
        const info=r?.[k+'Host'];
        if(!info || !(k==='mic' ? local.mic===id && local.virtual && r.microphoneTesting && r.allowMic : r.canForward && r.out===this.me && route.accept))continue;
        keep.add(key);
        let player=this.players.get(key);
        if(player?.p!==p||player.key!==info.key){
          player?.abort.abort();
          const current={p,key:info.key,abort:new AbortController(),live:false};
          player=current;this.players.set(key,current);
          this.io.playAudio([{host:p.socket.remoteAddress,info}],current.abort.signal,k,(live,silent=false)=>{
            if(live===current.live && silent===current.silent)return;
            current.live=live;current.silent=silent;this.schedule();
          }).catch(()=>{});
        }
        route[k==='out'?'playing':'recording']=player.live;
        if(k==='out' && player.silent)route.silent=true;
      }
      const signature=JSON.stringify(route);
      if(signature!==this.sent.get(p))try{p.send({type:'audio-state',route});this.sent.set(p,signature);}catch{}
    }
    // A saved route or a peer's status alone must never mute this machine.
    const output=this.hosts.get('out:'+local.out);
    this.io.mute?.set(!!(output?.host?.streaming && this.remote.get(output.p)?.playing));
    for(const [key,v] of this.players)if(!keep.has(key)){v.abort.abort();this.players.delete(key);}
  }
  reset(){
    this.io.mute?.set(false);
    for(const h of this.hosts.values())h.host?.close();
    for(const v of this.players.values())v.abort.abort();
    this.speakerRequests=new WeakMap();this.onceMic=new WeakSet();this.players.clear();this.hosts.clear();this.sent=new WeakMap();this.remote=new WeakMap();
  }
  close(){this.closed=true;this.reset();}
}
