import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,rm,writeFile} from 'node:fs/promises';
import {spawnSync} from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import {keepAliveChecks} from '../src/permission-policy.js';

const tool=name=>process.env.JAVA_HOME?path.join(process.env.JAVA_HOME,'bin',name+(process.platform==='win32'?'.exe':'')):name;
test('Android generated background contract, opt-out, boot proof and restart policy',
  {skip:spawnSync(tool('javac'),['-version']).status!==0},async()=>{
    const dir=await mkdtemp(path.join(os.tmpdir(),'lanlink-keepalive-'));
    const base='android/app/src/main/java/com/lanlink/app/';
    try{
      const runner=path.join(dir,'Check.java');
      await writeFile(runner,`package com.lanlink.app;
import java.util.*;
class Check {
 public static void main(String[] args){
   assert Arrays.equals(PermissionPolicy.KEEP_ALIVE,args);
   assert !Arrays.asList(PermissionPolicy.ALL).contains("keepAlive");
   Map<String,Object> checks=new HashMap<>();
   for(String key:args)checks.put(key,true);
   assert KeepAlivePolicy.status("android",checks).equals("保活正常");
   for(String key:args){
     checks.put(key,"true");assert !PermissionPolicy.keepAliveReady(checks);
     checks.remove(key);assert !PermissionPolicy.keepAliveReady(checks);
     checks.put(key,false);assert !PermissionPolicy.keepAliveReady(checks);
     checks.put(key,true);
   }
   for(int mask=0;mask<16;mask++){
     boolean enabled=(mask&1)!=0,selected=(mask&2)!=0,stopped=(mask&4)!=0,exit=(mask&8)!=0;
     assert KeepAlivePolicy.bootAllowed(enabled,selected,stopped,exit)==(mask==3);
     assert KeepAlivePolicy.restart(enabled,selected,stopped)==((mask&7)==3);
     assert KeepAlivePolicy.enableAfterInjection(selected,stopped)==((mask&6)==0);
   }
   // Both possible Shizuku identities must match the permission provider.
   for(int uid:new int[]{0,2000,10000,-1}){
     assert ShellIdentity.accepts(false,false,-1,uid)==(uid==2000);
     assert ShellIdentity.accepts(false,true,-1,uid)==(uid==0);
     for(int granted:new int[]{0,2000,10000,-1}){
       boolean accepted=(granted==0||granted==2000) && granted==uid;
       assert ShellIdentity.accepts(true,false,granted,uid)==accepted;
     }
   }
   assert !KeepAlivePolicy.previousShutdown(-1,0);
   assert !KeepAlivePolicy.previousShutdown(1,3);
   assert !KeepAlivePolicy.previousShutdown(2,2);
   assert KeepAlivePolicy.previousShutdown(1,2);
   assert !KeepAlivePolicy.bootVerified(true,-1,-1);
   assert !KeepAlivePolicy.bootVerified(true,1,2);
   assert !KeepAlivePolicy.bootVerified(false,2,2);
   assert KeepAlivePolicy.bootVerified(true,2,2);
 }
}`);
      const compile=spawnSync(tool('javac'),['-encoding','UTF-8','-d',dir,runner,base+'PermissionPolicy.java',base+'KeepAlivePolicy.java',base+'ShellIdentity.java'],{encoding:'utf8'});
      assert.equal(compile.status,0,compile.stderr);
      const run=spawnSync(tool('java'),['-ea','-cp',dir,'com.lanlink.app.Check',...keepAliveChecks],{encoding:'utf8'});
      assert.equal(run.status,0,run.stderr);
    }finally{await rm(dir,{recursive:true,force:true});}
});
