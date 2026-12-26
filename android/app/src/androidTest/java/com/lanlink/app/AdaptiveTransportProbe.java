package com.lanlink.app;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Deterministic weak-link regressions; no device input or screen permission required. */
final class AdaptiveTransportProbe {
  static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
  static String run() throws Exception {
    check(BulkTransfer.mediaBudget(4000000,false)==8*BulkTransfer.MIB,"healthy video leaves file capacity");
    check(BulkTransfer.mediaBudget(4000000,true)==75000,"congested video protects feedback");
    check(BulkTransfer.mediaBudget(500000,false)==9375,"weak links preserve small records");
    check(BulkTransfer.requestedRate(Wire.obj())==32*BulkTransfer.MIB,"legacy file ceiling");
    check(BulkTransfer.requestedRate(Wire.obj("maxRate",128*BulkTransfer.MIB))==BulkTransfer.MAX_RATE,"fast file ceiling");
    long[] clock={1000};
    QuicMotion.Sender sender=new QuicMotion.Sender(()->clock[0]);
    QuicMotion.Receiver receiver=new QuicMotion.Receiver();
    receiver.accept(sender.move(Wire.obj("kind","relative","dx",5,"dy",0)));
    clock[0]+=30;sender.move(Wire.obj("kind","relative","dx",10,"dy",0));
    clock[0]+=30;List<JSONObject> recovered=receiver.accept(sender.move(Wire.obj("kind","relative","dx",15,"dy",0)));
    check(recovered.size()==1&&recovered.get(0).getDouble("dx")==25,"brief loss preserves physical distance");
    for(int i=0;i<20;i++){clock[0]+=50;sender.move(Wire.obj("kind","relative","dx",10,"dy",0));}
    recovered=receiver.accept(sender.snapshot);check(recovered.size()==1&&recovered.get(0).getDouble("dx")==30,"long outage keeps only fresh movement");
    sender.move(Wire.obj("kind","relative","dx",600,"dy",0));clock[0]+=5000;
    check(receiver.accept(sender.barrier()).isEmpty(),"late click does not replay old movement");
    check(receiver.accept(sender.snapshot).isEmpty(),"delayed datagram is consumed by barrier");
    check(receiver.accept(sender.move(Wire.obj("kind","relative","dx",5,"dy",0))).get(0).getDouble("dx")==5,"live movement resumes from new baseline");

    List<Runnable> work=new ArrayList<>();List<Integer> delivered=new ArrayList<>();QuicInputQueue queue=new QuicInputQueue(work::add);
    queue.add(null,()->delivered.add(0));queue.add(Wire.obj("kind","move","epoch",sender.epoch,"seq",3),()->delivered.add(3));queue.add(Wire.obj("kind","move","epoch",sender.epoch,"seq",2),()->delivered.add(2));
    while(!work.isEmpty())work.remove(0).run();check(delivered.equals(java.util.Arrays.asList(0,3)),"reordering cannot replace a newer queued snapshot");

    AdaptiveVideo adaptive=new AdaptiveVideo(()->clock[0]),other=new AdaptiveVideo(()->clock[0]);
    for(int i=0;i<20;i++){clock[0]+=1000;adaptive.feedback(Wire.obj("delayMs",0,"rttMs",350),0);}
    check(adaptive.rate>=1500000&&adaptive.rate<=2000000,"initial slow link has finite bitrate budget");check(other.rate==4000000,"another viewer is independent");
    for(int i=0;i<20;i++){clock[0]+=2100;adaptive.feedback(Wire.obj("delayMs",200,"rttMs",350),0);}
    check(adaptive.rate==500000,"minimum bitrate is bounded");
    for(int i=0;i<30;i++){clock[0]+=1000;adaptive.feedback(Wire.obj("delayMs",0,"rttMs",10,"frames",0,"sampleAgeMs",5000),0);}
    check(adaptive.rate==500000,"stale reports cannot raise bitrate");
    for(int i=0;i<180;i++){clock[0]+=1000;adaptive.feedback(Wire.obj("delayMs",0,"rttMs",10,"frames",30),0);}
    check(adaptive.rate==8000000,"healthy link gradually recovers within upper bound");
    videoRecovery();
    motionPacing();
    InputHeartbeatProbe.run();
    return "PASS: short/long mouse loss, stale click, reordered queue, per-viewer bitrate, 4-24ms adaptive mouse pacing and independent encrypted TCP/USB heartbeats";
  }

  static void videoRecovery() throws Exception {
    long[] now = {10000};
    AdaptiveVideo a = new AdaptiveVideo(() -> now[0]);
    a.configure(AdaptiveVideo.MAX_RATE, 60);
    JSONObject sample = Wire.obj("frames",30,"sampleAgeMs",10,"stalledMs",10,"delayMs",95,"rttMs",15);
    check(!a.updateFrameRate(sample,0,60) && a.fps==60, "one transient peak");
    now[0]+=1000;
    check(a.updateFrameRate(sample,0,60) && a.fps==30, "sustained pressure");
    now[0]+=1000;
    check(a.updateFrameRate(sample,0,60) && a.fps==24, "persistent pressure reaches floor");
    for(int i=0;i<18;i++){
      now[0]+=1000;
      sample.put("delayMs",10).put("recovering",i%4==3);
      a.updateFrameRate(sample,0,60);
      check(a.fps==24,"no probing through reference loss");
    }
    sample.put("recovering",false);
    for(int i=0;i<18;i++){
      now[0]+=1000;
      sample.put("delayMs",i%4==1?48:25);
      a.updateFrameRate(sample,0,60);
    }
    check(a.fps==60,"six healthy samples in eight restore both steps");
    check(a.updateFrameRate(sample.put("delayMs",200),0,60) && a.fps==30,"immediate severe reduction");
    for(int i=0;i<15;i++){
      now[0]+=1000;
      a.updateFrameRate(sample.put("delayMs",10),20000,60);
    }
    check(a.fps==30,"persistently queued data prevents frame rate increase");
    AdaptiveVideo slow = new AdaptiveVideo(() -> now[0]);
    slow.configure(AdaptiveVideo.MAX_RATE,60);
    slow.softwareSource();
    check(slow.fps==30 && slow.rate==AdaptiveVideo.LEGACY_RATE,"software source starts conservatively");
    for(int i=0;i<30;i++){
      now[0]+=1000;
      slow.feedback(sample,0);
      slow.updateFrameRate(sample,0,30);
    }
    check(slow.fps==30 && slow.rate==12000000,"leave headroom for large pictures");
    sample.put("delayMs",110).put("frames",16);
    for(int i=0;i<2;i++){
      now[0]+=1000;
      check(!slow.updateFrameRate(sample,0,30),"brief software pressure keeps codec");
    }
    now[0]+=1000;
    check(slow.updateFrameRate(sample,0,30) && slow.fps==24,"sustained pressure reduces cadence");
    sample.put("delayMs",10);
    for(int i=0;i<10;i++){
      now[0]+=1000;
      check(!slow.updateFrameRate(sample,0,30),"overloaded source must not probe faster cadence");
    }
    sample.put("frames",24);
    for(int i=0;i<6;i++){
      now[0]+=1000;
      slow.updateFrameRate(sample,0,30);
    }
    check(slow.fps==30,"software cadence resumes after load subsides");
    now[0]+=1000;
    check(slow.updateFrameRate(sample.put("delayMs",210),0,30) && slow.fps==24,"severe software congestion");
    sample.put("rttMs",48).put("delayMs",52);
    for(int i=0;i<12;i++){
      now[0]+=1000;
      check(!slow.updateFrameRate(sample.put("frames",20),0,30),"jitter needs full cadence");
    }
    // End the previous sample window before checking the eighth-sample boundary.
    now[0]+=3000;
    for(int i=0;i<8;i++){
      now[0]+=1000;
      check(!slow.updateFrameRate(sample.put("frames",24).put("needKey",i==7),0,30),
          "no early vote or recovery through loss");
    }
    sample.put("needKey",false);
    for(int i=0;i<8;i++){
      now[0]+=1000;
      check(slow.updateFrameRate(sample.put("delayMs",i%4==1?68:52),0,30)==(i==7),
          "six of eight full cadence samples recover through moderate jitter");
    }
    check(slow.fps==30,"recover 24 to 30 under jitter");
    sample.put("delayMs",10).put("rttMs",15);
    for(int i=0;i<30;i++){
      now[0]+=1000;
      a.feedback(sample.put("frames",60),0);
      a.updateFrameRate(sample,0,60);
    }
    check(a.rate==AdaptiveVideo.MAX_RATE && a.fps==60,"fast hardware retains negotiated ceiling");
  }

  static void motionPacing() {
    long[] now={0};
    QuicMotion.Pacing stable=new QuicMotion.Pacing(()->now[0]);
    for(int i=0;i<20;i++){now[0]+=200;stable.feedback(200d,0L);}
    check(stable.interval==4,"stable propagation RTT does not slow mouse");
    QuicMotion.Pacing newRoute=new QuicMotion.Pacing(()->now[0]);
    newRoute.feedback(8d,0L);
    for(int i=0;i<120;i++){now[0]+=100;newRoute.feedback(200d,0L);}
    check(newRoute.interval==4&&newRoute.rttBuckets.size()<=20,"stable replacement route recovers within 12s with bounded RTT history");
    QuicMotion.Pacing queue=new QuicMotion.Pacing(()->now[0]);
    queue.feedback(null,131072L);check(queue.interval==24,"severe queue pressure has a 24ms ceiling");
    now[0]+=150;queue.feedback(10d,null);check(queue.interval==24,"RTT-only report cannot erase fresh queue pressure");
    int good=queue.good;long queueAt=queue.queueAt,rttAt=queue.rttAt;
    queue.feedback(null,null);check(queue.good==good&&queue.queueAt==queueAt&&queue.rttAt==rttAt,"empty report preserves all feedback state");
    queue.feedback(Double.NaN,0L);check(queue.queueAt==queueAt,"invalid sample cannot clear valid queue pressure");
    for(int i=0;i<20;i++){now[0]+=100;queue.feedback(null,0L);}
    check(queue.interval==4,"healthy Datagram queue reports recover without reliable RPC samples");
    QuicMotion.Pacing spike=new QuicMotion.Pacing(()->now[0]);
    spike.feedback(10d,0L);now[0]+=200;spike.feedback(210d,null);
    check(spike.interval==8,"rising RTT adds one bounded pacing step");
    now[0]+=200;spike.feedback(210d,null);check(spike.interval==12,"sustained RTT growth reaches modest coalescing delay");
    for(int i=0;i<35;i++){now[0]+=100;spike.feedback(null,0L);}
    check(spike.interval==4,"expired RTT sample cannot prevent queue-led recovery");
    QuicMotion.Pacing expiredQueue=new QuicMotion.Pacing(()->now[0]);
    expiredQueue.feedback(null,131072L);
    for(int i=0;i<20;i++){now[0]+=150;expiredQueue.feedback(20d,null);}
    check(expiredQueue.interval==4,"expired queue pressure does not survive fresh healthy RTT indefinitely");
    check(QuicMotion.rttSample("keepControl",Wire.obj())&&QuicMotion.rttSample("linkPing",Wire.obj()),"lightweight lease and ping are RTT samples");
    for(String kind:new String[]{"move","relative","button","key","wheel"})check(QuicMotion.rttSample("input",Wire.obj("kind",kind)),"input RTT sample "+kind);
    for(String method:new String[]{"videoOpen","videoKeep","fileBytes","text","acquire"})check(!QuicMotion.rttSample(method,Wire.obj()),"application work is not RTT: "+method);
    check(!QuicMotion.rttSample("input",Wire.obj("kind","navigation")),"slow navigation action is not RTT");
    check(TouchpadView.nextPollDelay(0)==4&&TouchpadView.nextPollDelay(4)==0&&TouchpadView.nextPollDelay(8)==0&&TouchpadView.nextPollDelay(200)==0,"touchpad subtracts RPC duration instead of adding fixed latency");
  }
}
