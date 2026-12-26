//! One shared quiche engine for Windows/macOS (C ABI) and Android (JNI).
//! Network data never carries IPC base64: streams and DATAGRAM payloads are binary.
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use rand::RngCore;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{collections::{HashMap,VecDeque},ffi::{CStr,CString},net::{SocketAddr,UdpSocket},os::raw::c_char,sync::{Arc,Mutex,Condvar,mpsc},thread,time::{Duration,Instant}};

const LIMIT:usize=8*1024*1024;
const PART:usize=1024;
struct Write {bytes:Vec<u8>,at:usize}
mod video_parts;
use video_parts::Assembly;
struct VideoWrite {channel:u32,seq:u32,bytes:Vec<u8>,index:usize,at:Instant}
// An IDR starts an independent chain. Do not make it wait behind stale
// pictures from the same channel, or disturb another viewer/channel.
fn admit_video(queue:&mut VecDeque<VideoWrite>, frame:VideoWrite)->Result<(),String>{
    if frame.bytes.starts_with(&[2,1]) {
        queue.retain(|old|old.channel!=frame.channel);
    }
    if queue.len()>=2 {return Err("video congested".into())}
    queue.push_back(frame);
    Ok(())
}

#[test]
fn recovery_idr_replaces_only_its_own_channel(){
    let mut q=VecDeque::new();
    let picture=|channel,seq,key|VideoWrite{channel,seq,bytes:vec![2,key],index:0,at:Instant::now()};
    admit_video(&mut q,picture(1,1,0)).unwrap();
    admit_video(&mut q,picture(2,1,0)).unwrap();
    assert!(admit_video(&mut q,picture(1,2,0)).is_err());
    admit_video(&mut q,picture(1,3,1)).unwrap();
    assert_eq!((q[0].channel,q[1].seq),(2,3));
}
struct State {
  conn:quiche::Connection,cid:Vec<u8>,owner:String,client:bool,ready:bool,pin:String,
  auth_id:Value,next:u64,reads:HashMap<u64,Vec<u8>>,writes:HashMap<u64,Write>,
  requests:HashMap<u64,(Value,Instant)>,parts:Assembly,seq:HashMap<u32,u32>,
  video:VecDeque<VideoWrite>,repair:Option<VideoWrite>,
}
enum Event { Json(Value), Motion(u64, Vec<u8>), Video(u64,String,u32,u32,Vec<u8>) }
impl Event {
  fn json(self)->Value {
    match self {
      Self::Json(v)=>v,
      Self::Motion(conn,b)=>json!({"event":"motion","conn":conn,"data":B64.encode(b)}),
      Self::Video(conn,owner,channel,sequence,b)=>json!({"event":"video","conn":conn,"owner":owner,"channel":channel,"sequence":sequence,"data":B64.encode(b)}),
    }
  }
}
type Events = Arc<(Mutex<VecDeque<Event>>, Condvar)>;
enum Command { Json(Value), Motion(u64, Vec<u8>), Video(u64,u64,u32,Vec<u8>) }
pub struct Engine {tx:mpsc::SyncSender<Command>,events:Events,wake:UdpSocket,address:SocketAddr}
fn push(events:&Events,event:Event){let mut q=events.0.lock().unwrap();if q.len()<256{q.push_back(event);}else{q.clear();q.push_back(Event::Json(json!({"event":"overflow"})));}events.1.notify_one();}
fn wait_socket(socket:&UdpSocket,timeout:Duration){
  let ms=timeout.as_micros().div_ceil(1000).min(100) as i32;
  #[cfg(unix)] unsafe {use std::os::fd::AsRawFd;let mut p=libc::pollfd{fd:socket.as_raw_fd(),events:libc::POLLIN,revents:0};libc::poll(&mut p,1,ms);}
  #[cfg(windows)] unsafe {use std::os::windows::io::AsRawSocket;use windows_sys::Win32::Networking::WinSock::{WSAPoll,WSAPOLLFD,POLLRDNORM};let mut p=WSAPOLLFD{fd:socket.as_raw_socket() as _,events:POLLRDNORM,revents:0};WSAPoll(&mut p,1,ms);}
}
fn emit(events:&Events,v:Value){push(events,Event::Json(v));}
fn body(v:&Value)->Result<Vec<u8>,String>{let b=B64.decode(v["data"].as_str().unwrap_or("")).map_err(|_|"invalid base64")?;if b.len()>LIMIT{return Err("payload too large".into())}Ok(b)}
fn legacy_motion(bytes:&[u8])->bool{serde_json::from_slice::<Value>(bytes).is_ok_and(|v|matches!(v["kind"].as_str(),Some("move"|"relative")))}
fn encode(kind:u8,data:&[u8])->Vec<u8>{let mut b=Vec::with_capacity(data.len()+1);b.push(kind);b.extend_from_slice(data);b}
fn random()->Vec<u8>{let mut b=vec![0;16];rand::thread_rng().fill_bytes(&mut b);b}
fn hex(bytes:&[u8])->String{bytes.iter().map(|b|format!("{b:02x}")).collect()}
fn config(_dir:&str)->Result<(quiche::Config,String),String>{
  let cert=rcgen::generate_simple_self_signed(vec!["lanlink.local".into()]).map_err(|e|e.to_string())?;
  let fp=hex(&Sha256::digest(cert.cert.der()));
  let result=(||{let mut builder=boring::ssl::SslContextBuilder::new(boring::ssl::SslMethod::tls()).map_err(|e|e.to_string())?;
    let certificate=boring::x509::X509::from_der(cert.cert.der()).map_err(|e|e.to_string())?;
    let key=boring::pkey::PKey::private_key_from_pem(cert.key_pair.serialize_pem().as_bytes()).map_err(|e|e.to_string())?;
    builder.set_certificate(&certificate).map_err(|e|e.to_string())?;builder.set_private_key(&key).map_err(|e|e.to_string())?;
    // Membership is authenticated by the one-use ticket and the pinned DER fingerprint.
    // Loading the system CA store is unnecessary and can fail in restricted processes.
    let mut c=quiche::Config::with_boring_ssl_ctx_builder(quiche::PROTOCOL_VERSION,builder).map_err(|e|e.to_string())?;
    c.verify_peer(false);c.set_application_protos(&[b"lanlink-quic/1"]).map_err(|e|e.to_string())?;
    c.set_max_idle_timeout(15000);c.set_max_recv_udp_payload_size(1350);c.set_max_send_udp_payload_size(1350);
    c.set_initial_max_data(16*1024*1024);c.set_initial_max_stream_data_bidi_local(LIMIT as u64+1);c.set_initial_max_stream_data_bidi_remote(LIMIT as u64+1);
    c.set_initial_max_streams_bidi(40);c.set_disable_active_migration(true);c.enable_dgram(true,256,256);Ok((c,fp))})();
  result
}
fn start(host:&str,dir:&str)->Result<Engine,String>{
  let socket=UdpSocket::bind(host).map_err(|e|e.to_string())?;socket.set_nonblocking(true).map_err(|e|e.to_string())?;
  // A frame consists of many small UDP packets; the OS default buffer can drop bursts.
  #[cfg(unix)] unsafe {use std::os::fd::AsRawFd;let size=2*1024*1024i32;libc::setsockopt(socket.as_raw_fd(),libc::SOL_SOCKET,libc::SO_RCVBUF,&size as *const _ as *const _,std::mem::size_of_val(&size) as _);}
  #[cfg(windows)] unsafe {use std::os::windows::io::AsRawSocket;use windows_sys::Win32::Networking::WinSock::{setsockopt,SOL_SOCKET,SO_RCVBUF};let size=2*1024*1024i32;setsockopt(socket.as_raw_socket() as _,SOL_SOCKET,SO_RCVBUF,&size as *const _ as *const _,std::mem::size_of_val(&size) as _);}
  let local=socket.local_addr().map_err(|e|e.to_string())?;let (cfg,fp)=config(dir)?;
  let (tx,rx)=mpsc::sync_channel(256);let events=Arc::new((Mutex::new(VecDeque::new()),Condvar::new()));let out=events.clone();
  let wake=UdpSocket::bind(if local.is_ipv4(){"127.0.0.1:0"}else{"[::1]:0"}).map_err(|e|e.to_string())?;let address=SocketAddr::new(if local.ip().is_unspecified(){wake.local_addr().unwrap().ip()}else{local.ip()},local.port());
  emit(&events,json!({"event":"ready","port":local.port(),"fingerprint":fp,"motionV2":2,"videoV2":2,"videoParity":1,"videoRepair":1}));thread::spawn(move||run(socket,local,cfg,rx,out));Ok(Engine{tx,events,wake,address})
}
fn run(socket:UdpSocket,local:SocketAddr,mut cfg:quiche::Config,rx:mpsc::Receiver<Command>,events:Events){
  let mut states:HashMap<u64,State>=HashMap::new();let mut next_conn=1u64;
  let mut tickets:HashMap<String,(String,Instant)>=HashMap::new();let mut packet=vec![0;65536];let mut send=vec![0;1350];let mut stats_at=Instant::now();
  let mut paced:Vec<(Instant,SocketAddr,Vec<u8>,u64)>=Vec::new();
  loop {
    let now=Instant::now();let mut i=0;while i<paced.len(){if paced[i].0<=now{let (_,to,bytes,_)=paced.remove(i);let _=socket.send_to(&bytes,to);}else{i+=1;}}
    for _ in 0..256 {match rx.try_recv(){Ok(command)=>{
      let mut video=None;
      let cmd=match command {Command::Json(v)=>v,
        Command::Video(id,conn,channel,bytes)=>{
          video=Some(bytes);
          json!({"op":"video","id":id.to_string(),"conn":conn,"channel":channel})
        },
        Command::Motion(cid,bytes)=>{
        if let Some(s)=states.get_mut(&cid){if s.ready {s.conn.dgram_purge_outgoing(|b|b.first()==Some(&3));let mut b=vec![3];b.extend(bytes);let _=s.conn.dgram_send(&b);}}continue;
      }};
      let id=cmd["id"].clone();let op=cmd["op"].as_str().unwrap_or("");
      if op=="stop"{for s in states.values_mut(){let _=s.conn.close(true,0,b"closed");}return;}
      let result:Result<Option<Value>,String>=(||{
        if op=="resetTickets" {tickets.clear();return Ok(Some(json!({})));}
        if op=="ticket" {let token=cmd["ticket"].as_str().ok_or("ticket required")?;if token.len()!=64||tickets.len()>=32{return Err("ticket limit".into())}tickets.insert(token.into(),(cmd["owner"].as_str().unwrap_or("").into(),Instant::now()+Duration::from_secs(6)));return Ok(Some(json!({})));}
        if op=="connect" {
          if states.len()>=16{return Err("connection limit".into())}let remote:SocketAddr=cmd["address"].as_str().ok_or("address required")?.parse().map_err(|_|"invalid address")?;
          let cid=random();let conn=quiche::connect(Some("lanlink.local"),&quiche::ConnectionId::from_ref(&cid),local,remote,&mut cfg).map_err(|e|e.to_string())?;
          let mut s=State{conn,cid,owner:cmd["owner"].as_str().unwrap_or("").into(),client:true,ready:false,pin:cmd["fingerprint"].as_str().unwrap_or("").into(),auth_id:id.clone(),next:4,reads:HashMap::new(),writes:HashMap::new(),requests:HashMap::new(),parts:Assembly::default(),seq:HashMap::new(),video:VecDeque::new(),repair:None};
          s.writes.insert(0,Write{bytes:encode(4,cmd["ticket"].as_str().unwrap_or("").as_bytes()),at:0});states.insert(next_conn,s);next_conn+=1;return Ok(None);
        }
        let cid=cmd["conn"].as_u64().ok_or("connection required")?;let s=states.get_mut(&cid).ok_or("connection ended")?;
        if op=="close"{s.conn.close(true,0,b"closed").map_err(|e|e.to_string())?;return Ok(Some(json!({})));}
        if !s.ready{return Err("connection not authenticated".into())}
        if op=="request" {if s.requests.len()>=32{return Err("request limit".into())}let bytes=body(&cmd)?;let stream=s.next;s.next+=4;let _=s.conn.stream_priority(stream,if cmd["priority"].as_u64()==Some(0){0}else{127},true);s.writes.insert(stream,Write{bytes:encode(1,&bytes),at:0});s.requests.insert(stream,(id.clone(),Instant::now()+Duration::from_millis(cmd["timeout"].as_u64().unwrap_or(15000).min(120000))));return Ok(None);}
        if op=="reply" {let stream=cmd["stream"].as_u64().ok_or("stream required")?;s.writes.insert(stream,Write{bytes:encode(2,&body(&cmd)?),at:0});return Ok(Some(json!({})));}
        if op=="datagram" {let b=body(&cmd)?;if b.len()>1024{return Err("datagram too large".into())}if legacy_motion(&b){s.conn.dgram_purge_outgoing(|queued|queued.first()==Some(&1)&&legacy_motion(&queued[1..]));}let mut p=vec![1];p.extend(b);s.conn.dgram_send(&p).map_err(|e|e.to_string())?;return Ok(Some(json!({"queued":s.conn.dgram_send_queue_byte_size()})));}
        if op=="repair" {
          let frame=s.repair.take().ok_or("repair expired")?;
          if cmd["channel"]!=frame.channel || cmd["sequence"]!=frame.seq || frame.at.elapsed().as_millis()>100 {
            return Err("repair expired".into())
          }
          let indices=cmd["indices"].as_array().ok_or("indices required")?;
          if indices.len()>4 {return Err("repair limit".into())}
          for index in indices {
            let i=index.as_u64().ok_or("invalid index")?;
            if i>=frame.bytes.len().div_ceil(PART) as u64 || s.conn.dgram_send_queue_len()>=8 {break}
            if s.conn.dgram_send_buf(video_parts::fragment(&frame,i as usize)).is_err(){break}
          }
          return Ok(Some(json!({})));
        }
        if op=="video" {
          let bytes=match video.take(){Some(bytes)=>bytes,None=>body(&cmd)?};
          if bytes.len()<16||bytes.len()>4*1024*1024{return Err("video size".into())}
          let channel=cmd["channel"].as_u64().ok_or("channel required")? as u32;
          if bytes[0]==3 && bytes[6]==2 && bytes.len()==16 {
            let mut ping=vec![7];ping.extend(channel.to_be_bytes());ping.extend(bytes);
            let _=s.conn.dgram_send_buf(ping);
            return Ok(Some(json!({"queued":s.conn.dgram_send_queue_byte_size()})));
          }
          if bytes.starts_with(&[2,1]) {s.repair=None;}
          let seq=s.seq.entry(channel).or_insert(0);let frame=*seq;*seq=seq.wrapping_add(1);
          admit_video(&mut s.video,VideoWrite{channel,seq:frame,bytes,index:0,at:Instant::now()})?;
          return Ok(Some(json!({"sequence":frame,"queued":s.conn.dgram_send_queue_byte_size()+s.video.iter().map(|v|v.bytes.len()-v.index*PART).sum::<usize>()})));
        }
        Err("unknown operation".into())
      })();match result{Ok(Some(value))=>emit(&events,json!({"id":id,"result":value})),Ok(None)=>(),Err(e)=>emit(&events,json!({"id":id,"error":e}))}
    },Err(mpsc::TryRecvError::Empty)=>break,Err(mpsc::TryRecvError::Disconnected)=>return}}
    for _ in 0..512 {match socket.recv_from(&mut packet){Ok((len,from))=>{
      let Ok(h)=quiche::Header::from_slice(&mut packet[..len],16) else{continue};
      let mut key=states.iter().find(|(_,s)|s.cid.as_slice()==h.dcid.as_ref()).map(|(k,_)|*k);
      if key.is_none()&&h.ty==quiche::Type::Initial&&states.len()<16 {
        let cid=h.dcid.as_ref().to_vec();if let Ok(conn)=quiche::accept(&quiche::ConnectionId::from_ref(&cid),None,local,from,&mut cfg){let s=State{conn,cid,owner:String::new(),client:false,ready:false,pin:String::new(),auth_id:Value::Null,next:1,reads:HashMap::new(),writes:HashMap::new(),requests:HashMap::new(),parts:Assembly::default(),seq:HashMap::new(),video:VecDeque::new(),repair:None};states.insert(next_conn,s);key=Some(next_conn);next_conn+=1;}
      }
      if let Some(k)=key{let s=states.get_mut(&k).unwrap();let result=s.conn.recv(&mut packet[..len],quiche::RecvInfo{from,to:local});if std::env::var_os("LANLINK_QUIC_DEBUG").is_some(){eprintln!("recv {local} {k} {len} {result:?} established {}",s.conn.is_established());}}
    },Err(e)if e.kind()==std::io::ErrorKind::WouldBlock=>break,Err(_)=>break}}
    tickets.retain(|_,(_,until)|*until>Instant::now());
    let stats_due=stats_at.elapsed()>Duration::from_millis(100);if stats_due{stats_at=Instant::now();}let mut remove=Vec::new();
    for (&key,s) in states.iter_mut(){
      if s.conn.is_established()&&s.client&&!s.ready&&!s.pin.is_empty(){let fp=s.conn.peer_cert().map(|b|hex(&Sha256::digest(b))).unwrap_or_default();if fp!=s.pin{let _=s.conn.close(true,1,b"certificate mismatch");}else{s.pin.clear();}}
      let readable:Vec<_>=s.conn.readable().collect();
      for stream in readable {loop {let mut data=vec![0;65536];match s.conn.stream_recv(stream,&mut data){Ok((n,fin))=>{
        let buffered:usize=s.reads.values().map(|b|b.len()).sum();if buffered+n>16*1024*1024||!s.ready&&(stream!=0||n>65){let _=s.conn.close(true,2,b"stream limit");break}let b=s.reads.entry(stream).or_default();if b.len()+n>if s.ready{LIMIT+1}else{65}{let _=s.conn.close(true,2,b"stream limit");break}b.extend_from_slice(&data[..n]);if !fin{continue}let b=s.reads.remove(&stream).unwrap();if b.is_empty(){break}
        if stream==0&&!s.ready {
          if !s.client&&b[0]==4 {let token=String::from_utf8_lossy(&b[1..]);if let Some((owner,until))=tickets.remove(token.as_ref()){if until>Instant::now(){s.owner=owner;s.ready=true;s.writes.insert(0,Write{bytes:vec![4],at:0});emit(&events,json!({"event":"connected","conn":key,"owner":s.owner}));}else{let _=s.conn.close(true,1,b"ticket expired");}}else{let _=s.conn.close(true,1,b"unauthorized");}}
          else if s.client&&b==[4]&&s.pin.is_empty(){s.ready=true;emit(&events,json!({"id":s.auth_id,"result":{"conn":key}}));emit(&events,json!({"event":"connected","conn":key,"owner":s.owner}));}
          else{let _=s.conn.close(true,1,b"unauthorized");}
        }else if s.ready&&b[0]==1{emit(&events,json!({"event":"request","conn":key,"owner":s.owner,"stream":stream,"data":B64.encode(&b[1..])}));}
        else if s.ready&&b[0]==2{if let Some((id,_))=s.requests.remove(&stream){emit(&events,json!({"id":id,"result":{"data":B64.encode(&b[1..])}}));}}
        else{let _=s.conn.close(true,1,b"unauthorized");}break
      },Err(quiche::Error::Done)=>break,Err(_)=>{s.reads.remove(&stream);break}}}}
      let writes:Vec<_>=s.writes.keys().copied().collect();for stream in writes {if s.client&&!s.ready&&!s.pin.is_empty(){continue}let w=s.writes.get_mut(&stream).unwrap();match s.conn.stream_send(stream,&w.bytes[w.at..],true){Ok(n)=>{w.at+=n;if w.at==w.bytes.len(){s.writes.remove(&stream);}},Err(quiche::Error::Done)=>(),Err(_)=>{s.writes.remove(&stream);}}}
      if s.repair.as_ref().is_some_and(|f|f.at.elapsed().as_millis()>100){s.repair=None;}
      if s.ready {for _ in 0..512 {let mut b=vec![0;1350];let Ok(n)=s.conn.dgram_recv(&mut b) else{break};b.truncate(n);
        if b.first()==Some(&3)&&b.len()==105{push(&events,Event::Motion(key,b[1..].to_vec()));}
        else if b.first()==Some(&1){emit(&events,json!({"event":"datagram","conn":key,"owner":s.owner,"data":B64.encode(&b[1..])}));}
        else if b.len()==21 && b[0]==7 && b[5]==3 && b[11]==2 {
          let channel=u32::from_be_bytes(b[1..5].try_into().unwrap());
          push(&events,Event::Video(key,s.owner.clone(),channel,u32::MAX,b[5..].to_vec()));
        }
        else if let Some((channel,seq,indices))=video_parts::request(&b) {
          if s.repair.as_ref().is_some_and(|f| f.channel==channel && f.seq==seq) {
            // Recheck the active screen lease in the owner before sending anything.
            emit(&events,json!({"event":"videoMissing","conn":key,"channel":channel,"sequence":seq,"indices":indices}));
          }
        }
        else if let Some((channel,seq,bytes,repaired))=s.parts.receive(&b) {
          if repaired {emit(&events,json!({"event":"videoRepaired","conn":key,"channel":channel,"sequence":seq}));}
          push(&events,Event::Video(key,s.owner.clone(),channel,seq,bytes));
        } else if let Some(request)=s.parts.missing(&b) {
          let _=s.conn.dgram_send_buf(request);
        }
      }}
      let expired:Vec<_>=s.requests.iter().filter(|(_,(_,at))|*at<=Instant::now()).map(|(k,_)|*k).collect();for stream in expired{let (id,_)=s.requests.remove(&stream).unwrap();s.writes.remove(&stream);let _=s.conn.stream_shutdown(stream,quiche::Shutdown::Read,3);let _=s.conn.stream_shutdown(stream,quiche::Shutdown::Write,3);emit(&events,json!({"id":id,"error":"QUIC request timeout"}));}
      if s.conn.timeout().is_some_and(|t|t.is_zero()){s.conn.on_timeout();}
      // Reserve DATAGRAM queue space for mouse input and pace large keyframes in pieces.
      while s.ready&&s.conn.dgram_send_queue_len()<8&&s.conn.dgram_send_queue_byte_size()<8*1024 {
        let Some(v)=s.video.front_mut() else{break};
        if v.at.elapsed()>Duration::from_millis(150){
          emit(&events,json!({"event":"videoExpired","conn":key,"channel":v.channel,"sequence":v.seq,"sentParts":v.index}));
          s.video.pop_front();
          continue
        }
        let count=v.bytes.len().div_ceil(PART);
        let p=video_parts::fragment(v,v.index);
        if s.conn.dgram_send_buf(p).is_err(){break}v.index+=1;if v.index==count{
          // Redundancy is expendable. Never hold a picture or retry it for parity.
          if let Some(parity)=video_parts::parity(v) { let _=s.conn.dgram_send_buf(parity); }
          let keep=video_parts::repairable(v);
          let finished=s.video.pop_front();
          if keep {s.repair=finished;}
        }
      }
      while paced.len()<16 {match s.conn.send(&mut send){Ok((n,info))=>{if info.at>Instant::now(){paced.push((info.at,info.to,send[..n].to_vec(),key));}else{let _=socket.send_to(&send[..n],info.to);}},Err(quiche::Error::Done)=>break,Err(_)=>break}}
      if s.conn.is_closed(){if std::env::var_os("LANLINK_QUIC_DEBUG").is_some(){eprintln!("QUIC closed {local} {key}: local {:?}, remote {:?}",s.conn.local_error(),s.conn.peer_error());}remove.push(key);}
      if stats_due&&s.ready{emit(&events,json!({"event":"stats","conn":key,
        "oldestMs":s.video.front().map_or(0,|v|v.at.elapsed().as_millis() as u64),
        "pacedBytes":paced.iter().filter(|p|p.3==key).map(|p|p.2.len()).sum::<usize>(),
        "queued":s.conn.dgram_send_queue_byte_size()+s.video.iter().map(|v|v.bytes.len()-v.index*PART).sum::<usize>()}));}
    }
    for key in remove {if let Some(s)=states.remove(&key){emit(&events,json!({"event":"closed","conn":key,"owner":s.owner}));if !s.ready&&s.client{emit(&events,json!({"id":s.auth_id,"error":"QUIC authentication failed"}));}for (_, (id,_))in s.requests{emit(&events,json!({"id":id,"error":"QUIC 连接已断开"}));}}}
    // UDP arrival and local commands wake this wait. QUIC deadlines and paced
    // packets determine the timeout; idle engines no longer spin every 2ms.
    let now=Instant::now();let mut timeout=Duration::from_millis(100);
    for s in states.values(){if let Some(t)=s.conn.timeout(){timeout=timeout.min(t);}for (_,at) in s.requests.values(){timeout=timeout.min(at.saturating_duration_since(now));}if !s.video.is_empty(){timeout=timeout.min(Duration::from_millis(1));}}
    for (at,_,_,_) in &paced{timeout=timeout.min(at.saturating_duration_since(now));}
    wait_socket(&socket,timeout);
  }
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_start(host:*const c_char,dir:*const c_char)->*mut Engine{
  if host.is_null()||dir.is_null(){return std::ptr::null_mut()}let host=CStr::from_ptr(host).to_string_lossy();let dir=CStr::from_ptr(dir).to_string_lossy();match start(&host,&dir){Ok(e)=>Box::into_raw(Box::new(e)),Err(e)=>{eprintln!("LanLink QUIC initialization: {e}");std::ptr::null_mut()}}
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_command(engine:*mut Engine,input:*const c_char)->i32{
  if engine.is_null()||input.is_null(){return -1}let Ok(v)=serde_json::from_slice(CStr::from_ptr(input).to_bytes())else{return -1};if (*engine).tx.try_send(Command::Json(v)).is_err(){return -1}let _=(*engine).wake.send_to(&[0],(*engine).address);0
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_poll(engine:*mut Engine)->*mut c_char{
  if engine.is_null(){return std::ptr::null_mut()}let mut q=(&(*engine).events).0.lock().unwrap();if q.is_empty(){return std::ptr::null_mut()}let values:Vec<_>=q.drain(..).map(Event::json).collect();CString::new(serde_json::to_vec(&values).unwrap()).unwrap().into_raw()
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_free(text:*mut c_char){if !text.is_null(){drop(CString::from_raw(text));}}
#[no_mangle] pub unsafe extern "C" fn ll_quic_stop(engine:*mut Engine){if !engine.is_null(){let e=Box::from_raw(engine);let _=e.tx.send(Command::Json(json!({"op":"stop"})));let _=e.wake.send_to(&[0],e.address);}}

// Binary events: total length (u32), then [kind:u8, length:u32, payload].
// Kind 0 is an ordinary JSON event; kind 1 is conn:u64 + a motion record.
#[no_mangle] pub unsafe extern "C" fn ll_quic_motion(engine:*mut Engine,conn:u64,data:*const u8,len:usize)->i32{
  if engine.is_null()||data.is_null()||len!=104{return -1}
  let bytes=std::slice::from_raw_parts(data,len).to_vec();
  if (*engine).tx.try_send(Command::Motion(conn,bytes)).is_err(){return -1}
  let _=(*engine).wake.send_to(&[0],(*engine).address);0
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_video(engine:*mut Engine,id:u64,conn:u64,channel:u32,data:*const u8,len:usize)->i32{
  if engine.is_null()||data.is_null()||!(16..=4*1024*1024).contains(&len){return -1}
  let bytes=std::slice::from_raw_parts(data,len).to_vec();
  enqueue_video(engine,id,conn,channel,bytes)
}
// Borrow both slices only for this synchronous call. The worker receives a
// single owned allocation, avoiding a second full-frame copy in Node.
#[no_mangle] pub unsafe extern "C" fn ll_quic_video_parts(engine:*mut Engine,id:u64,conn:u64,channel:u32,header:*const u8,data:*const u8,len:usize)->i32{
  if engine.is_null()||header.is_null()||data.is_null()||len==0||len>4*1024*1024-16{return -1}
  let mut bytes=Vec::with_capacity(16+len);
  bytes.extend_from_slice(std::slice::from_raw_parts(header,16));
  bytes.extend_from_slice(std::slice::from_raw_parts(data,len));
  enqueue_video(engine,id,conn,channel,bytes)
}
unsafe fn enqueue_video(engine:*mut Engine,id:u64,conn:u64,channel:u32,bytes:Vec<u8>)->i32{
  if (*engine).tx.try_send(Command::Video(id,conn,channel,bytes)).is_err(){return -1}
  let _=(*engine).wake.send_to(&[0],(*engine).address);0
}
// Only callers using the new entry point can receive kind 2. Old binaries
// keep their JSON video events, including when linked to a newer library.
#[no_mangle] pub unsafe extern "C" fn ll_quic_wait_packet(engine:*mut Engine)->*mut u8{wait_packet(engine,false)}
#[no_mangle] pub unsafe extern "C" fn ll_quic_wait_media(engine:*mut Engine)->*mut u8{wait_packet(engine,true)}
unsafe fn wait_packet(engine:*mut Engine,media:bool)->*mut u8{
  if engine.is_null(){return std::ptr::null_mut()}
  let events=&(*engine).events;let q=events.0.lock().unwrap();
  let (mut q,_)=events.1.wait_timeout_while(q,Duration::from_millis(100),|q|q.is_empty()).unwrap();
  if q.is_empty(){return std::ptr::null_mut()}
  let mut out=vec![0u8;4];
  let batch=std::mem::take(&mut *q);
  drop(q);
  for event in batch {
    let start=out.len();
    out.extend([0;5]);
    match event {
      Event::Video(conn,_,channel,seq,data) if media=>{
        out[start]=2;
        out.extend(conn.to_be_bytes());
        out.extend(channel.to_be_bytes());
        out.extend(seq.to_be_bytes());
        out.extend(data);
      },
      Event::Motion(conn,data)=>{out[start]=1;out.extend(conn.to_be_bytes());out.extend(data);},
      other=>serde_json::to_writer(&mut out,&other.json()).unwrap(),
    }
    let n=(out.len()-start-5) as u32;
    out[start+1..start+5].copy_from_slice(&n.to_be_bytes());
  }
  let len=out.len() as u32;out[..4].copy_from_slice(&len.to_be_bytes());Box::into_raw(out.into_boxed_slice()) as *mut u8
}
#[no_mangle] pub unsafe extern "C" fn ll_quic_free_packet(data:*mut u8){if !data.is_null(){let len=u32::from_be_bytes(std::slice::from_raw_parts(data,4).try_into().unwrap()) as usize;drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(data,len)));}}

#[cfg(target_os="android")]
mod android {
  use super::*;use jni::{JNIEnv,objects::{JClass,JString,JByteArray},sys::{jlong,jint,jstring,jbyteArray}};
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_video(env:JNIEnv,_class:JClass,engine:jlong,id:jlong,conn:jlong,channel:jlong,data:JByteArray)->jint{
    let Ok(b)=env.convert_byte_array(data)else{return -1};
    if engine==0 || !(16..=4*1024*1024).contains(&b.len()){return -1}
    unsafe{enqueue_video(engine as *mut Engine,id as u64,conn as u64,channel as u32,b)}
  }
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_waitMedia(env:JNIEnv,_class:JClass,engine:jlong)->jbyteArray{
    unsafe{
      let p=ll_quic_wait_media(engine as *mut Engine);
      if p.is_null(){return std::ptr::null_mut()}
      let len=u32::from_be_bytes(std::slice::from_raw_parts(p,4).try_into().unwrap()) as usize;
      let result=env.byte_array_from_slice(std::slice::from_raw_parts(p,len)).map(|a|a.into_raw()).unwrap_or(std::ptr::null_mut());
      ll_quic_free_packet(p);
      result
    }
  }
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_start(mut env:JNIEnv,_class:JClass,host:JString,dir:JString)->jlong{let Ok(h)=env.get_string(&host)else{return 0};let Ok(d)=env.get_string(&dir)else{return 0};let h=CString::new(h.to_bytes()).unwrap();let d=CString::new(d.to_bytes()).unwrap();unsafe{ll_quic_start(h.as_ptr(),d.as_ptr()) as jlong}}
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_command(mut env:JNIEnv,_class:JClass,engine:jlong,data:JString)->jint{let Ok(s)=env.get_string(&data)else{return -1};let s=CString::new(s.to_bytes()).unwrap();unsafe{ll_quic_command(engine as *mut Engine,s.as_ptr())}}
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_poll(env:JNIEnv,_class:JClass,engine:jlong)->jstring{unsafe{let p=ll_quic_poll(engine as *mut Engine);if p.is_null(){return std::ptr::null_mut()}let result=env.new_string(CStr::from_ptr(p).to_string_lossy()).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut());ll_quic_free(p);result}}
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_motion(env:JNIEnv,_class:JClass,engine:jlong,conn:jlong,data:JByteArray)->jint{let Ok(b)=env.convert_byte_array(data)else{return -1};unsafe{ll_quic_motion(engine as *mut Engine,conn as u64,b.as_ptr(),b.len())}}
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_waitPacket(env:JNIEnv,_class:JClass,engine:jlong)->jbyteArray{unsafe{let p=ll_quic_wait_packet(engine as *mut Engine);if p.is_null(){return std::ptr::null_mut()}let len=u32::from_be_bytes(std::slice::from_raw_parts(p,4).try_into().unwrap()) as usize;let result=env.byte_array_from_slice(std::slice::from_raw_parts(p,len)).map(|a|a.into_raw()).unwrap_or(std::ptr::null_mut());ll_quic_free_packet(p);result}}
  #[no_mangle] pub extern "system" fn Java_com_lanlink_app_QuicNative_stop(_env:JNIEnv,_class:JClass,engine:jlong){unsafe{ll_quic_stop(engine as *mut Engine);}}
}
