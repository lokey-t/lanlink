package com.lanlink.app;
import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;
import java.net.Socket;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Runs only via the disposable-emulator instrumentation runner. */
final class StagingProbe {
  static boolean hasStatus(View view, String status) {
    if (view instanceof TextView && view.isShown()) {
      String text = ((TextView) view).getText().toString();
      return text.equals(status) || text.endsWith(" · " + status);
    }
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++)
        if (hasStatus(group.getChildAt(i), status)) return true;
    }
    return false;
  }
  static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
  static View find(View v,String label){if(label.contentEquals(v.getContentDescription()==null?"":v.getContentDescription())||v instanceof TextView&&label.contentEquals(((TextView)v).getText()))return v;if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){View found=find(((ViewGroup)v).getChildAt(i),label);if(found!=null)return found;}return null;}
  static void page(Instrumentation test,Activity activity,String name)throws Exception{Field page=MainActivity.class.getDeclaredField("page"),selected=MainActivity.class.getDeclaredField("centerSelection");page.setAccessible(true);selected.setAccessible(true);Method render=MainActivity.class.getDeclaredMethod("renderPage");render.setAccessible(true);test.runOnMainSync(()->{try{page.set(activity,name);selected.set(activity,"");render.invoke(activity);}catch(Exception e){throw new RuntimeException(e);}});test.waitForIdleSync();}
  static void screenshot(Instrumentation test,Activity activity,String name)throws Exception{Thread.sleep(350);try(FileOutputStream out=new FileOutputStream(new File(activity.getFilesDir(),name+".png"))){test.getUiAutomation().takeScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG,100,out);}}
  static android.view.accessibility.AccessibilityNodeInfo button(android.view.accessibility.AccessibilityNodeInfo node,String label){if(node==null)return null;if(node.getText()!=null&&(node.getText().toString().equalsIgnoreCase(label)||node.getText().toString().equals(label.equals("use this folder")?"使用此文件夹":label.equals("allow")?"允许":label)))return node;for(int i=0;i<node.getChildCount();i++){android.view.accessibility.AccessibilityNodeInfo found=button(node.getChild(i),label);if(found!=null)return found;}return null;}
  static boolean clickSystem(Instrumentation test,String label,long timeout)throws Exception{long end=System.currentTimeMillis()+timeout;while(System.currentTimeMillis()<end){android.view.accessibility.AccessibilityNodeInfo node=button(test.getUiAutomation().getRootInActiveWindow(),label);if(node!=null){while(!node.isClickable()&&node.getParent()!=null)node=node.getParent();return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);}Thread.sleep(100);}return false;}
  static String run(Instrumentation test,Activity activity,LinkService service,Bundle args)throws Exception{
    SharedPreferences prefs=activity.getSharedPreferences("identity",0);boolean before=prefs.getBoolean("allow_clipboard",true);prefs.edit().putBoolean("allow_clipboard",true).apply();DeviceConsent consent=service.consent;CountDownLatch done=new CountDownLatch(1);Wire peer=null;
    for(JSONObject r:new ArrayList<>(service.staging.rows.values()))service.staging.remove(r.getString("id"));service.staging.clearExports();
    try{
      IntentFilter filter=new IntentFilter(Intent.ACTION_SEND);Intent multiple=new Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream");check(activity.getPackageManager().queryIntentActivities(multiple,0).stream().anyMatch(r->r.activityInfo.packageName.equals(activity.getPackageName())),"multiple file share target registered");
      peer=new Wire(new Socket("10.0.2.2",Integer.parseInt(args.getString("stagingSmokePort"))),Wire.obj("id",service.deviceId,"name","文件分享测试手机","capabilities",service.capabilities()),Wire.parseToken(args.getString("stagingSmokeToken")),new Wire.Listener(){
        public void ready(Wire p){service.consent=new DeviceConsent(Wire.obj(p.id,Wire.obj("clipboard",true,"input",false,"screen",false)).toString());service.ready(p);}
        public void closed(Wire p){service.closed(p);}
        public void message(Wire p,JSONObject m){if("request".equals(m.optString("type"))&&"testStaging".equals(m.optString("method"))){service.jobs.execute(()->{try{JSONObject a=m.optJSONObject("args"),result=Wire.obj();String step=a.optString("step"),id=a.optString("id");
          if(step.equals("status")){JSONArray rows=service.staging.list();for(int i=0;i<rows.length();i++){JSONObject row=rows.getJSONObject(i);if(row.optString("state").equals("ready")){JSONArray files=row.getJSONArray("files");for(int j=0;j<files.length();j++){JSONObject f=files.getJSONObject(j);try(InputStream in=activity.getContentResolver().openInputStream(service.staging.uri(row.getString("id"),f.getString("relative")))){f.put("sha256",Wire.hex(Wire.sha(in.readAllBytes())));}}}}result.put("outgoing",service.staging.outgoingList());result.put("files",rows).put("owner",service.controlledBy()==null?JSONObject.NULL:service.controlledBy()).put("shell",service.shell.ready());}
          if(step.equals("stop-control")){
            Field owner=LinkService.class.getDeclaredField("owner");owner.setAccessible(true);owner.set(service,p.id);
            Field session=LinkService.class.getDeclaredField("ownerEdgeSession");session.setAccessible(true);session.set(service,a.getString("session"));
            service.stopInbound();
          }
          if(step.equals("start"))service.staging.start(id);
          if(step.equals("accept-notification")){
            Notification notification=null;long until=System.currentTimeMillis()+4000;
            while(notification==null&&System.currentTimeMillis()<until){for(android.service.notification.StatusBarNotification n:service.getSystemService(NotificationManager.class).getActiveNotifications())if(n.getId()==17)notification=n.getNotification();if(notification==null)Thread.sleep(30);}
            check(notification!=null&&notification.actions.length==2,"pending file has actionable system notification");notification.actions[0].actionIntent.send();
          }
          if(step.equals("cancel"))service.staging.cancel(id);
          if(step.equals("cancel-outgoing")){service.staging.cancelOutgoing(id);boolean denied=false;try{service.staging.begin(p,id,false);}catch(Exception expected){denied=true;}check(denied,"late non-resume begin cannot reactivate cancelled export");service.staging.offerOutgoing(id,false);service.staging.remoteStopped(p,id,true,"late download failure");check(service.staging.exports.get(id).optString("state").equals("cancelled"),"queued initial send and late failure preserve cancellation");}
          if(step.equals("retry-outgoing"))service.staging.retryOutgoing(id);
          if(step.equals("outgoing-clear")){for(JSONObject row:new ArrayList<>(service.staging.exports.values()))service.staging.removeOutgoing(row.getJSONObject("offer").getString("id"));}
          if(step.equals("partial-clean")){check(!service.staging.running.contains(id),"cancelled worker exited");check(!new File(service.staging.root,id+".part").exists(),"cancelled transfer removes partial files");JSONObject row=service.staging.rows.get(id);service.staging.accept(p,Wire.obj("offer",row.getJSONObject("offer"),"start",true));check(row.optString("state").equals("cancelled")&&!service.staging.running.contains(id),"late initial offer cannot reactivate cancelled download");}
          if(step.equals("delete-protection")){
            JSONObject row=service.staging.ready(id);
            check(row!=null,"ready file exists");
            Method delete=MainActivity.class.getDeclaredMethod("confirmDeletion",List.class,boolean.class);
            delete.setAccessible(true);
            test.runOnMainSync(()->{
              try{delete.invoke(activity,Collections.singletonList(row),false);}
              catch(Exception e){throw new RuntimeException(e);}
            });
            screenshot(test,activity,"staging-delete-confirmation");
            android.view.accessibility.AccessibilityNodeInfo dialog=test.getUiAutomation().getRootInActiveWindow();
            check(button(dialog,"同时删除文件")!=null && button(dialog,"仅删除记录")!=null,"explicit file and record deletion choices");
            check(clickSystem(test,"取消",5000),"unsaved deletion can be cancelled");
            check(service.staging.ready(id)!=null,"cancellation retains file and record");
          }
          if(step.equals("remove"))service.staging.remove(id);
          if(step.equals("poll"))service.staging.poll();
          if(step.equals("reload")){StagingFiles restored=new StagingFiles(service);result.put("files",restored.list());}
          if(step.equals("sending-ui")){page(test,activity,"center");check(hasStatus(activity.getWindow().getDecorView(),"等待对方接收"),"slow receiver is visibly waiting, not completed");screenshot(test,activity,"staging-sending");}
          if(step.equals("ui")){page(test,activity,"center");View root=activity.getWindow().getDecorView();check(find(root,"控制中心页面")!=null,"new dock entry");check(root.findViewWithTag("control-tile-files")!=null&&root.findViewWithTag("control-tile-clipboard")!=null,"feature chooser");String title=service.staging.list().length()==0?"剪贴板":"文件暂存区";check(find(root,title)!=null,"default section based on inbox");screenshot(test,activity,"staging-"+(service.staging.list().length()==0?"empty":"files"));}
          if(step.equals("save")){JSONObject row=service.staging.ready(id);Uri output=Uri.fromFile(new File(activity.getFilesDir(),"saved-stage-probe.bin"));service.staging.saveFile(id,output);try(InputStream in=activity.getContentResolver().openInputStream(output)){result.put("sha256",Wire.hex(Wire.sha(in.readAllBytes())));}check(!service.staging.rows.containsKey(id),"successful save removes row");}
          if(step.equals("save-failure")){boolean failed=false;try{service.staging.saveFile(id,Uri.parse("content://missing-provider-test/output"));}catch(Exception expected){failed=true;}check(failed&&service.staging.ready(id)!=null,"failed save retains received file");}
          if(step.equals("save-folder")){String document="primary:Download/"+a.optString("folderName","LanLinkStagingProbe");Uri initial=android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",document);Instrumentation.ActivityMonitor monitor=new Instrumentation.ActivityMonitor(){public Instrumentation.ActivityResult onStartActivity(Intent intent){if(Intent.ACTION_OPEN_DOCUMENT_TREE.equals(intent.getAction()))intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,initial);return null;}};test.addMonitor(monitor);try{JSONObject row=null;JSONArray list=service.staging.list();for(int i=0;i<list.length();i++)if(list.getJSONObject(i).optString("id").equals(id))row=list.getJSONObject(i);check(row!=null,"folder exists");JSONObject selected=row;Method save=MainActivity.class.getDeclaredMethod("saveStage",JSONObject.class);save.setAccessible(true);test.runOnMainSync(()->{try{save.invoke(activity,selected);}catch(Exception e){throw new RuntimeException(e);}});check(clickSystem(test,"use this folder",5000),"system directory selection");check(clickSystem(test,"allow",5000),"system folder grant");long deadline=System.currentTimeMillis()+8000;while(service.staging.rows.containsKey(id)&&System.currentTimeMillis()<deadline)Thread.sleep(100);check(!service.staging.rows.containsKey(id),"folder saved then removed");Uri tree=android.provider.DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents",document);Uri child=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,document+"/资料文件夹/子目录/内容.txt");try(InputStream in=activity.getContentResolver().openInputStream(child)){result.put("sha256",Wire.hex(Wire.sha(in.readAllBytes())));}Uri empty=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,document+"/资料文件夹/空文件夹");try(android.database.Cursor cursor=activity.getContentResolver().query(empty,new String[]{android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE},null,null,null)){check(cursor!=null&&cursor.moveToFirst()&&cursor.getString(0).equals(android.provider.DocumentsContract.Document.MIME_TYPE_DIR),"empty folder saved");}}finally{test.removeMonitor(monitor);}}
          if(step.equals("share-ui")||step.equals("share-cancel-ui")||step.equals("share-idempotent")||step.equals("prepare-failure")){ArrayList<Uri> uris=new ArrayList<>();File root=new File(activity.getFilesDir(),"received");root.mkdirs();for(int i=0;i<2;i++){File file=new File(root,UUID.randomUUID()+"-手机分享"+i+".txt");byte[] bytes=new byte[400001+i];Arrays.fill(bytes,(byte)(41+i));Files.write(file.toPath(),bytes);uris.add(new Uri.Builder().scheme("content").authority("com.lanlink.app.received").appendPath(file.getName()).build());}if(step.equals("prepare-failure")){int beforeCount=service.staging.exports.size();uris.set(1,Uri.parse("content://missing-provider-test/no-file"));boolean failed=false;try{service.staging.share(p,uris);}catch(Exception expected){failed=true;}check(failed&&service.staging.exports.size()==beforeCount,"preparing a batch is atomic when a later URI is unreadable");}
            else if(step.equals("share-idempotent")){String requestId=UUID.randomUUID().toString();service.staging.share(p,uris,requestId);service.staging.share(p,uris,requestId);}
            else {Intent share=new Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain").putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);Method handle=MainActivity.class.getDeclaredMethod("handleIntent",Intent.class);handle.setAccessible(true);test.runOnMainSync(()->{try{handle.invoke(activity,share);}catch(Exception e){throw new RuntimeException(e);}});Thread.sleep(1600);Field field=MainActivity.class.getDeclaredField("shareDialog");field.setAccessible(true);Dialog dialog=(Dialog)field.get(activity);check(dialog!=null&&dialog.isShowing(),"system share opens device chooser");screenshot(test,activity,"staging-share");test.runOnMainSync(()->{View item=find(dialog.getWindow().getDecorView(),"文件分享测试电脑");check(item!=null,"online destination");while(!item.isClickable()&&item.getParent() instanceof View)item=(View)item.getParent();check(item.performClick(),"select destination sends files");for(int tap=0;tap<8;tap++)item.performClick();if(step.equals("share-cancel-ui"))dialog.dismiss();});}}
          p.send(Wire.obj("type","response","id",m.getString("id"),"result",result));if(step.equals("finish"))done.countDown();
        }catch(Throwable e){try{p.send(Wire.obj("type","response","id",m.optString("id"),"error",e.toString()));}catch(Exception ignored){}}});return;}service.message(p,m);}
      });peer.start();check(done.await(180,TimeUnit.SECONDS),"staging fixture finished");return "PASS: Android/Desktop staged files, provider view, saved content and removal, failed save retention, transient offers, share-sheet device chooser and control center";
    }finally{if(peer!=null)peer.close();service.consent=consent;prefs.edit().putBoolean("allow_clipboard",before).apply();}
  }
}
