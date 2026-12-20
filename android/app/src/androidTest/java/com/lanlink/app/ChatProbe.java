package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import org.json.*;

// Render disposable records without touching real group membership, transfers or clipboard data.
final class ChatProbe {
  static void run(Instrumentation test,MainActivity activity) throws Exception {
    long now=System.currentTimeMillis();
    List<JSONObject> transfers=new ArrayList<>(Arrays.asList(
        obj("id","in","state","receiving","name","设计素材.zip","sourceName","MacBook Pro","created",now,"size",524288000,"received",356515840,"bytesPerSecond",20971520),
        obj("id","failed","state","failed","name","设计方案.docx","targetName","工作电脑","created",now-60000,"error","设备离线","size",320000),
        obj("id","out","state","completed","name","湖畔日落.jpg","targetName","工作电脑","created",now-120000,"size",6081740),
        obj("id","pdf","state","ready","name","项目说明.pdf","sourceName","工作电脑","created",now-240000,"size",2516582)));
    JSONArray clips=new JSONArray()
        .put(obj("name","MacBook Pro","source","other","at",now,"id","a","text","周五下午三点开会，记得带上最新的设计稿。"))
        .put(obj("name","本机","source","local","at",now-60000,"id","b","text","https://example.com/design"))
        .put(obj("name","工作电脑","source","work","at",now-120000,"id","c","text","npm run build"));
    for(int i=0;i<12;i++){
      transfers.add(obj("id","old"+i,"state","ready","name","资料"+i+".pdf","sourceName","工作电脑","created",now-300000-i*10000,"size",130000));
      clips.put(obj("name","工作电脑","source","work","at",now-300000-i*10000,"id","old"+i,"text","历史消息 "+i));
    }
    for(String page:new String[]{"files","local","clipboard"}){
      test.runOnMainSync(()->{
        try{
          set(activity,"page","center");set(activity,"centerSelection",page.equals("local")?"files":page);set(activity,"localFiles",page.equals("local"));
          Method render=MainActivity.class.getDeclaredMethod("renderPage");render.setAccessible(true);render.invoke(activity);
          Field field=MainActivity.class.getDeclaredField("layout");field.setAccessible(true);
          ((LinearLayout)field.get(activity)).removeAllViews();
          if(page.equals("local")){
            List<JSONObject> grid=new ArrayList<>(transfers.subList(0,4));
            for(String name:new String[]{"会议纪要.docx","费用明细.xlsx","方案展示.pptx","项目资料","旅行照片.jpg","设计素材.zip","演示.mp4","录音.mp3"}){
              grid.add(obj("id",name,"type",name.equals("项目资料")?"folder":"file","state","ready","hidden",true,"name",name,"created",now-86400000L*grid.size()));
            }
            activity.transferHistory(grid);
          }else if(page.equals("files"))activity.transferHistory(transfers);
          else activity.clipboardHistory(clips,"local");
        }catch(Exception e){throw new AssertionError(e);}
      });
      // The receiving shimmer schedules frames continuously. Wait for a laid-out
      // viewport rather than waiting indefinitely for the main queue to idle.
      Field viewport=MainActivity.class.getDeclaredField("centerScroll");viewport.setAccessible(true);
      ScrollView area=(ScrollView)viewport.get(activity);
      for(int attempt=0;attempt<50;attempt++){
        Thread.sleep(50);
        if(area.getHeight()>0&&area.getChildAt(0).getHeight()>0&&!area.isLayoutRequested())break;
      }
      Thread.sleep(page.equals("files")?650:300);
      View root=activity.getWindow().getDecorView();
      if(!contains(root,page.equals("files")?"68%":page.equals("local")?"费用明细":"npm run build"))throw new AssertionError("Missing chat content: "+page);
      Bitmap shot=test.getUiAutomation().takeScreenshot();
      try(OutputStream out=new FileOutputStream(new File(activity.getCacheDir(),page+".png"))){
        shot.compress(Bitmap.CompressFormat.PNG,100,out);
      }finally{shot.recycle();}
      if(!page.equals("local")){
        Field sf=MainActivity.class.getDeclaredField("centerScroll"),bf=MainActivity.class.getDeclaredField("historyJump");
        sf.setAccessible(true);bf.setAccessible(true);
        ScrollView scroll=(ScrollView)sf.get(activity);
        View button=(View)bf.get(activity);
        if(button.isShown()||scroll.canScrollVertically(1))throw new AssertionError("Did not start at latest "+page+" y="+scroll.getScrollY()+" viewport="+scroll.getHeight()+" total="+scroll.getChildAt(0).getHeight()+" arrow="+button.isShown());
        test.runOnMainSync(()->scroll.scrollTo(0,0));Thread.sleep(350);
        if(!button.isShown())throw new AssertionError("Missing history arrow "+page);
        Bitmap history=test.getUiAutomation().takeScreenshot();
        try(OutputStream out=new FileOutputStream(new File(activity.getCacheDir(),page+"-history.png"))){
          history.compress(Bitmap.CompressFormat.PNG,100,out);
        }finally{history.recycle();}
        test.runOnMainSync(()->button.performClick());Thread.sleep(700);
        if(button.isShown()||scroll.canScrollVertically(1))throw new AssertionError("Jump to latest failed "+page);
      }
    }
  }
  private static void set(MainActivity activity,String key,Object value)throws Exception{
    Field f=MainActivity.class.getDeclaredField(key);f.setAccessible(true);f.set(activity,value);
  }
  private static boolean contains(View v,String text){
    if(v instanceof TextView && ((TextView)v).getText().toString().contains(text))return true;
    if(v instanceof ViewGroup){
      ViewGroup parent=(ViewGroup)v;
      for(int i=0;i<parent.getChildCount();i++)if(contains(parent.getChildAt(i),text))return true;
    }
    return false;
  }
}
