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
        obj("id","out","state","completed","name","湖畔日落.jpg","targetName","工作电脑","created",now-120000,"size",6081740),
        obj("id","pdf","state","ready","name","项目说明.pdf","sourceName","工作电脑","created",now-240000,"size",2516582)));
    JSONArray clips=new JSONArray()
        .put(obj("name","MacBook Pro","source","other","at",now,"id","a","text","周五下午三点开会，记得带上最新的设计稿。"))
        .put(obj("name","本机","source","local","at",now-60000,"id","b","text","https://example.com/design"))
        .put(obj("name","工作电脑","source","work","at",now-120000,"id","c","text","npm run build"));
    for(String page:new String[]{"files","clipboard"}){
      test.runOnMainSync(()->{
        try{
          set(activity,"page","center");set(activity,"centerSelection",page);
          Method render=MainActivity.class.getDeclaredMethod("renderPage");render.setAccessible(true);render.invoke(activity);
          Field field=MainActivity.class.getDeclaredField("layout");field.setAccessible(true);
          ((LinearLayout)field.get(activity)).removeAllViews();
          if(page.equals("files"))activity.transferHistory(transfers);
          else activity.clipboardHistory(clips,"local");
        }catch(Exception e){throw new AssertionError(e);}
      });
      test.waitForIdleSync();Thread.sleep(450);
      View root=activity.getWindow().getDecorView();
      if(!contains(root,page.equals("files")?"68%":"npm run build"))throw new AssertionError("Missing chat content: "+page);
      Bitmap shot=test.getUiAutomation().takeScreenshot();
      try(OutputStream out=new FileOutputStream(new File(activity.getCacheDir(),page+".png"))){
        shot.compress(Bitmap.CompressFormat.PNG,100,out);
      }finally{shot.recycle();}
    }
  }
  private static void set(MainActivity activity,String key,String value)throws Exception{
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
