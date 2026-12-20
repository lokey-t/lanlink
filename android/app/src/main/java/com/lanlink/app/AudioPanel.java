package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.app.*;
import android.content.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

final class AudioPanel {
  private final Activity activity;
  private final Ui ui;
  private final Consumer<JSONObject> action;
  private final Map<String,JSONObject> rows=new LinkedHashMap<>();
  private final String me;
  private static final class Drag {
    final JSONObject owner;
    final String kind;
    Drag(JSONObject row,String lane){owner=row;kind=lane;}
  }
  AudioPanel(Activity a,Ui ui,AudioSharing audio,Consumer<JSONObject> action){
    this.activity=a;this.ui=ui;this.action=action;
    JSONArray all=audio.rows();
    for(int i=0;i<all.length();i++){
      JSONObject item=all.optJSONObject(i);rows.put(item.optString("id"),item);
    }
    me=all.optJSONObject(0).optString("id");
  }
  private void move(JSONObject row,String kind,String target){
    action.accept(obj("owner",row.optString("id"),"rev",row.optLong("rev"),"controller",row.optString("controller"),
        "kind",kind,"target",target));
  }
  private void grant(JSONObject row,String key,String label){
    boolean enabled=!row.optBoolean(key);
    Consumer<Boolean> update=once->{
      if(enabled && key.equals("microphone") &&
          activity.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        activity.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},633);
      action.accept(obj("owner",me,"grant",key,"target",row.optString("id"),"enabled",enabled,"once",once));
    };
    if(!enabled){update.accept(false);return;}
    AlertDialog.Builder dialog=new AlertDialog.Builder(activity).setTitle("音频授权").setMessage(row.optString("name")+" · "+label+"？授权后会在条件满足时自动共享，可在此撤销。")
      .setPositiveButton("始终允许",(d,w)->update.accept(false)).setNegativeButton("取消",null);
    if(key.equals("microphone"))dialog.setNeutralButton("仅本次连接",(d,w)->update.accept(true));
    dialog.show();
  }
  private void menu(JSONObject owner,String kind,boolean settings){
    List<String> titles=new ArrayList<>();List<Runnable> actions=new ArrayList<>();
    if(settings&&!owner.optBoolean("local")){
      String[] labels={"允许管理本机音频","允许在本机播放","允许使用本机麦克风"};
      int i=0;
      for(String key:new String[]{"manage","listen","microphone"}){
        String label=labels[i++];titles.add((owner.optBoolean(key)?"✓ ":"")+label);
        actions.add(()->grant(owner,key,label));
      }
    }
    if(owner.optBoolean("ready")){
      if(!owner.optString("controller").isEmpty()){
        titles.add("跟随当前控制端");actions.add(()->move(owner,kind,"follow"));
      }
      for(JSONObject row:rows.values())if(row.optBoolean("ready")){
        titles.add((kind.equals("both")?"输入和输出":kind.equals("mic")?"输入":"输出")+" → "+row.optString("name"));
        actions.add(()->move(owner,kind,row.optString("id")));
      }
    }
    new AlertDialog.Builder(activity).setTitle(owner.optString("name")).setItems(titles.toArray(new String[0]),(d,w)->actions.get(w).run()).show();
  }
  private TextView chip(JSONObject owner,String kind){
    boolean mic=kind.equals("mic"), both=kind.equals("both");
    String status=owner.optString(kind+"Status");
    String label=both?"⠿":owner.optString("name")+(mic?" · 输入":" · 输出")+(status.isEmpty()?"":"\n"+status);
    TextView v=ui.text(label,both?20:12,mic?Ui.GREEN:Ui.PURPLE);
    v.setGravity(Gravity.CENTER);v.setMinHeight(ui.dp(46));v.setPadding(4,4,4,4);
    if(!both)v.setBackground(ui.shape(mic?Ui.MINT:Ui.LILAC,24));
    if(both)v.setContentDescription("一起移动输入和输出");
    v.setOnClickListener(x->menu(owner,kind,false));
    v.setOnLongClickListener(x->x.startDragAndDrop(ClipData.newPlainText("audio","audio"),new View.DragShadowBuilder(x),
        new Drag(owner,kind),0));
    return v;
  }
  private String name(String id){return rows.containsKey(id)?rows.get(id).optString("name"):"等待上线";}
  private boolean here(JSONObject owner,String id,String key){
    String dest=owner.optString(key);
    return id.equals(dest)||(!rows.containsKey(dest)&&id.equals(owner.optString("id")));
  }
  void render(LinearLayout body){
    body.addView(ui.title("音频共享 · "+rows.size()+" 台在线",20));
    body.addView(ui.text("长按拖动气泡，拖动 ⠿ 一起移动。点按可选设备，··· 管理授权。",13,Ui.MUTED));
    for(JSONObject dest:rows.values()){
      String id=dest.optString("id"), controller=dest.optString("controller");
      ui.gap(body,12);LinearLayout card=ui.card();LinearLayout header=ui.row();
      header.addView(ui.title(dest.optString("name"),16),new LinearLayout.LayoutParams(0,-2,1));
      TextView more=ui.text("···",20,Ui.PURPLE);more.setGravity(Gravity.CENTER);
      more.setOnClickListener(v->menu(dest,"both",true));header.addView(more,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(40)));card.addView(header);
      card.addView(ui.text(!dest.optBoolean("ready")?"对端未支持":controller.isEmpty()?(id.equals(me)?"本机":"在线"):"被控中 · "+name(controller),12,Ui.MUTED));
      if(dest.optBoolean("manageRequested")){
        card.addView(ui.text("对方申请管理本机音频",12,Ui.MUTED));
        card.addView(ui.button("允许管理本机音频",false,()->grant(dest,"manage","允许管理本机音频")));
      }else if(dest.has("canManage")){
        card.addView(ui.text(dest.optBoolean("canManage")?"可管理对方音频":"管理对方音频需对方授权",12,Ui.MUTED));
      }
      if(dest.optBoolean("microphone"))card.addView(ui.text("已授权本机麦克风",12,Ui.GREEN));
      if(dest.optBoolean("ready")&&(!id.equals(dest.optString("mic"))||!id.equals(dest.optString("out"))))
        card.addView(ui.text("输入 → "+name(dest.optString("mic"))+"    输出 → "+name(dest.optString("out")),12,Ui.MUTED));
      for(JSONObject owner:rows.values())if(owner.optBoolean("ready")){
        boolean mic=here(owner,id,"mic"),out=here(owner,id,"out");
        if(!mic&&!out)continue;
        ui.gap(card,8);LinearLayout line=ui.row();
        line.addView(mic?chip(owner,"mic"):new View(activity),new LinearLayout.LayoutParams(0,-2,1));
        line.addView(mic&&out?chip(owner,"both"):new View(activity),new LinearLayout.LayoutParams(ui.dp(34),-2));
        line.addView(out?chip(owner,"out"):new View(activity),new LinearLayout.LayoutParams(0,-2,1));card.addView(line);
      }
      card.setOnDragListener((v,event)->{
        if(!(event.getLocalState() instanceof Drag)||!dest.optBoolean("ready"))return false;
        switch(event.getAction()){
          case DragEvent.ACTION_DRAG_ENTERED:card.setBackground(ui.shape(Ui.LILAC,24));break;
          case DragEvent.ACTION_DROP:Drag drag=(Drag)event.getLocalState();move(drag.owner,drag.kind,id);break;
          case DragEvent.ACTION_DRAG_EXITED:case DragEvent.ACTION_DRAG_ENDED:card.setBackground(ui.shape(Ui.CARD,24));break;
        }
        return true;
      });
      body.addView(card);
    }
    ui.gap(body,12);body.addView(ui.text("被控时独立记忆，结束后恢复日常配置。系统声音转移需 Android 12+ 与 ADB 助手。仅在应用前台共享麦克风，手机暂不支持接收为系统麦克风。",12,Ui.MUTED));
  }
}
