package com.lanlink.app;

import android.content.Context;
import android.graphics.*;
import android.util.Xml;
import android.view.View;
import java.io.InputStream;
import java.util.*;
import org.xmlpull.v1.XmlPullParser;
import org.json.JSONObject;

/** Both bundled sprites use absolute M, L and Z commands. */
final class FileSymbols {
  private final Map<String,Picture> icons=new HashMap<>();
  FileSymbols(Context context){
    load(context,"file-icons.svg",false);
    load(context,"stage-actions.svg",true);
  }
  private void load(Context context,String asset,boolean action){
    try(InputStream stream=context.getAssets().open(asset)){
      XmlPullParser xml=Xml.newPullParser();
      xml.setInput(stream,"UTF-8");
      Picture icon=null;
      Canvas canvas=null;
      Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
      for(int event=xml.next();event!=XmlPullParser.END_DOCUMENT;event=xml.next()){
        if(event==XmlPullParser.END_TAG&&"symbol".equals(xml.getName())){icon.endRecording();continue;}
        if(event!=XmlPullParser.START_TAG)continue;
        if("symbol".equals(xml.getName())){
          int side=action?24:48;
          icon=new Picture();canvas=icon.beginRecording(side,side);
          if(action)icons.put(":"+xml.getAttributeValue(null,"id"),icon);
          else for(String ext:xml.getAttributeValue(null,"data-ext").split(" "))icons.put(ext,icon);
        }else if("path".equals(xml.getName())){
          if(action){
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeCap(Paint.Cap.ROUND);paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Float.parseFloat(xml.getAttributeValue(null,"stroke-width")));
            paint.setColor(Ui.PURPLE);
          }else paint.setColor(Color.parseColor(xml.getAttributeValue(null,"fill")));
          Path path=new Path();path.setFillType(Path.FillType.EVEN_ODD);
          String[] tokens=xml.getAttributeValue(null,"d").split(" ");
          for(int i=0;i<tokens.length;){
            String op=tokens[i++];
            if(op.equals("Z")){path.close();continue;}
            float x=Float.parseFloat(tokens[i++]),y=Float.parseFloat(tokens[i++]);
            if(op.equals("M"))path.moveTo(x,y);else path.lineTo(x,y);
          }
          canvas.drawPath(path,paint);
        }
      }
    }catch(Exception error){android.util.Log.e("LanLink",asset,error);}
  }
  View icon(Context context,JSONObject row){
    String name=row.optString("name");
    String key="folder".equals(row.optString("type"))?"folder":name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
    return image(context,icons.getOrDefault(key,icons.get("default")));
  }
  View action(Context context,String key){return image(context,icons.get(":"+key));}
  private View image(Context context,Picture picture){
    return new View(context){
      private final Rect bounds=new Rect();
      @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
        super.onSizeChanged(w,h,oldW,oldH);
        bounds.set(0,0,w,h);
      }
      @Override protected void onDraw(Canvas canvas){
        if(picture!=null)canvas.drawPicture(picture,bounds);
      }
    };
  }
}
