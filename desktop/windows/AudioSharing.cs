using System;
using System.Collections;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace LanLink.Desktop {
  public partial class MainWindow {
    Grid audioPage;
    Button audioNavigation;
    StackPanel audioBody;
    string audioStamp;
    object[] audioRows;
    object audioDrag;
    string audioKind;

    void ShowAudio() {
      Navigate(audioNavigation); HideContent();
      if(audioPage==null) {
        audioPage=SimplePage("音频共享",out audioBody);
        ((Grid)pageSurface.Child).Children.Add(audioPage);
      }
      audioPage.Visibility=Visibility.Visible; audioStamp=null;RefreshAudio();
    }
    void AudioCall(object args) {
      Run(async()=>{var result=await Client.Call("audio-route",args);await Refresh();NotifyTransient(Json.Text(result,"message"));});
    }
    void MoveAudio(object row,string kind,string target) {
      AudioCall(new {owner=Json.Text(row,"id"),kind,target,rev=Json.Get(row,"rev"),controller=Json.Text(row,"controller")});
    }
    static MenuItem AudioItem(string label,Action fn) {
      var item=new MenuItem {Header=label};item.Click+=delegate{fn();};return item;
    }
    void GrantAudio(object row,string grant,string label,bool on) {
      if(!on && !Confirm(this,"音频授权",Json.Text(row,"name")+" · "+label+"？授权后重连时会自动生效，可在此撤销。"))return;
      AudioCall(new {owner=Json.Text(State,"id"),target=Json.Text(row,"id"),grant,enabled=!on});
    }
    void AudioMenu(object row,string kind,bool settings) {
      var menu=new ContextMenu();
      if(settings && !Json.Flag(row,"local")) {
        var labels=new[]{"允许管理本机音频","允许在本机播放","允许使用本机麦克风"};
        int index=0;
        foreach(string grant in new[]{"manage","listen","microphone"}) {
          bool on=Json.Flag(row,grant);
          string label=labels[index++];
          if(grant=="microphone"&&!on)menu.Items.Add(AudioItem("仅本次连接允许使用麦克风",()=>
            AudioCall(new {owner=Json.Text(State,"id"),target=Json.Text(row,"id"),grant,enabled=true,once=true})));
          menu.Items.Add(AudioItem((on?"✓ ":"　")+label,()=>GrantAudio(row,grant,label,on)));
        }
        menu.Items.Add(new Separator());
      }
      if(Json.Flag(row,"ready")){
        if(Json.Text(row,"controller")!="")menu.Items.Add(AudioItem("跟随当前控制端",()=>MoveAudio(row,kind,"follow")));
        foreach(var dest in audioRows.Where(x=>Json.Flag(x,"ready"))){
          var name=Json.Text(dest,"name");string id=Json.Text(dest,"id");
          menu.Items.Add(AudioItem((kind=="both"?"输入和输出":kind=="mic"?"输入":"输出")+" → "+name,()=>MoveAudio(row,kind,id)));
        }
      }
      if(menu.Items.Count>0)menu.IsOpen=true;
    }
    Button AudioChip(object row,string kind) {
      string status=Json.Text(row,kind+"Status");
      string label=kind=="both"?"⠿":Json.Text(row,"name")+(kind=="mic"?" · 输入":" · 输出");
      var button=Button("",()=>AudioMenu(row,kind,false));
      button.Padding=new Thickness(6,5,6,5);button.MinHeight=42;
      button.Background=Brush(kind=="both"?"#FFFFFF":kind=="mic"?"#E3F3ED":"#ECEEFC");
      button.Foreground=Brush(kind=="mic"?"#2F8566":"#5B6BD5");button.BorderThickness=new Thickness(0);
      var content=new StackPanel{Orientation=Orientation.Horizontal,HorizontalAlignment=HorizontalAlignment.Center};
      if(kind!="both"){
        var icon=WindowShell.Glyph("audio-"+kind,18);icon.Margin=new Thickness(0,0,7,0);
        content.Children.Add(icon);
      }
      content.Children.Add(new TextBlock{MaxWidth=132,VerticalAlignment=VerticalAlignment.Center,Text=label+(status==""?"":"\n"+status),TextAlignment=TextAlignment.Center,
        TextTrimming=TextTrimming.CharacterEllipsis,FontSize=kind=="both"?20:13,Foreground=button.Foreground});
      button.Content=content;
      if(kind!="both"){
        var frame=new FrameworkElementFactory(typeof(Border));frame.SetValue(Border.CornerRadiusProperty,new CornerRadius(28));
        frame.SetValue(Border.BackgroundProperty,button.Background);
        var presenter=new FrameworkElementFactory(typeof(ContentPresenter));
        presenter.SetValue(FrameworkElement.VerticalAlignmentProperty,VerticalAlignment.Center);
        frame.AppendChild(presenter);button.Template=new ControlTemplate(typeof(Button)){VisualTree=frame};
        button.MouseEnter+=delegate{button.Opacity=0.78;};button.MouseLeave+=delegate{button.Opacity=1;};
      }
      button.ToolTip=kind=="both"?"一起移动输入和输出":label+" "+status;button.Cursor=Cursors.Hand;
      Point start=new Point();bool pressed=false;
      button.PreviewMouseLeftButtonDown+=(s,e)=>{start=e.GetPosition(button);pressed=true;};
      button.PreviewMouseLeftButtonUp+=delegate{pressed=false;};
      button.PreviewMouseMove+=(s,e)=>{
        if(!pressed||e.LeftButton!=MouseButtonState.Pressed||(e.GetPosition(button)-start).Length<6)return;
        pressed=false;button.ReleaseMouseCapture();audioDrag=row;audioKind=kind;
        try{DragDrop.DoDragDrop(button,new DataObject("LanLink.Audio",kind),DragDropEffects.Move);}
        finally{audioDrag=null;audioKind=null;}
      };
      return button;
    }
    void RefreshAudio(){
      var rows=(Json.Get(State,"audioRoutes") as IEnumerable??new object[0]).Cast<object>().ToArray();
      var sharing=rows.Where(r=>Json.Flag(r,"micSharing")).Select(r=>Json.Text(r,"name")).ToArray();
      if(audioNavigation!=null){
        audioNavigation.ToolTip=sharing.Length==0?"音频共享":"麦克风共享中 → "+string.Join("、",sharing);
        audioNavigation.BorderThickness=new Thickness(sharing.Length==0?0:3,0,0,0);
        audioNavigation.BorderBrush=Brush("#2F8566");
      }
      if(audioPage==null||audioPage.Visibility!=Visibility.Visible||audioDrag!=null)return;
      var stamp=new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(rows);
      if(audioStamp==stamp)return;audioStamp=stamp;audioRows=rows;audioBody.Children.Clear();
      audioBody.Children.Add(Text(rows.Length+" 台在线 · 拖动气泡切换设备，拖动 ⠿ 一起移动。点击 ··· 管理授权。",13,"#65748B"));
      Func<string,string> name=id=>rows.Where(r=>Json.Text(r,"id")==id).Select(r=>Json.Text(r,"name")).FirstOrDefault()??"等待上线";
      foreach(var dest in rows){
        string id=Json.Text(dest,"id"),controller=Json.Text(dest,"controller");
        var grid=new DockPanel {LastChildFill=true};
        var card=new Border{Background=Brush("#FFFFFF"),BorderBrush=Brush("#DFE5EF"),BorderThickness=new Thickness(1),CornerRadius=new CornerRadius(16),Padding=new Thickness(14,16,14,16),Margin=new Thickness(0,14,0,0),Child=grid,AllowDrop=true,MinHeight=98};
        var info=new StackPanel{Width=154,VerticalAlignment=VerticalAlignment.Center,Margin=new Thickness(0,0,10,0)};
        var heading=new DockPanel();
        heading.Children.Add(Text("●  ",13,"#2F8566"));
        var title=Text(Json.Text(dest,"name"),16);title.FontWeight=FontWeights.SemiBold;title.ToolTip=title.Text;
        heading.Children.Add(title);info.Children.Add(heading);
        info.Children.Add(Text(!Json.Flag(dest,"ready")?"对端未支持":controller!=""?"被控中 · "+name(controller):Json.Flag(dest,"local")?"本机 · 日常":"在线",12,"#65748B"));
        if(Json.Flag(dest,"manageRequested")){
          info.Children.Add(Text("对方申请管理本机音频",12,"#9A6E1F"));
          info.Children.Add(Button("允许管理本机音频",()=>GrantAudio(dest,"manage","允许管理本机音频",false)));
        }else if(Json.Get(dest,"canManage") is bool){
          info.Children.Add(Text(Json.Flag(dest,"canManage")?"可管理对方音频":"管理对方音频需对方授权",12,"#65748B"));
        }
        if(Json.Flag(dest,"microphone"))info.Children.Add(Text(Json.Flag(dest,"micSharing")?"麦克风共享中":"已授权本机麦克风",12,"#2F8566"));
        if(Json.Flag(dest,"ready")&&(Json.Text(dest,"mic")!=id||Json.Text(dest,"out")!=id))
          info.Children.Add(Text("输入 → "+name(Json.Text(dest,"mic"))+"\n输出 → "+name(Json.Text(dest,"out")),12,"#65748B"));
        DockPanel.SetDock(info,Dock.Left);grid.Children.Add(info);
        var menu=Button("···",()=>AudioMenu(dest,"both",true));menu.Padding=new Thickness(8);menu.BorderThickness=new Thickness(0);menu.VerticalAlignment=VerticalAlignment.Center;menu.ToolTip="一起移动或管理授权";
        DockPanel.SetDock(menu,Dock.Right);grid.Children.Add(menu);
        var stack=new StackPanel{VerticalAlignment=VerticalAlignment.Center};grid.Children.Add(stack);
        foreach(var owner in rows.Where(x=>Json.Flag(x,"ready")).OrderBy(x=>x==dest?0:1)){
          Func<string,bool> here=k=>Json.Text(owner,k)==id||owner==dest&&name(Json.Text(owner,k))=="等待上线";
          if(!here("mic")&&!here("out"))continue;
          var line=new Grid{Margin=new Thickness(3,4,8,4)};
          line.ColumnDefinitions.Add(new ColumnDefinition());line.ColumnDefinitions.Add(new ColumnDefinition{Width=new GridLength(36)});line.ColumnDefinitions.Add(new ColumnDefinition());
          foreach(string k in new[]{"mic","both","out"}){
            if(k=="both"?!(here("mic")&&here("out")):!here(k))continue;
            var chip=AudioChip(owner,k);Grid.SetColumn(chip,k=="mic"?0:k=="both"?1:2);line.Children.Add(chip);
          }
          stack.Children.Add(line);
        }
        if(stack.Children.Count==0&&Json.Flag(dest,"ready")){
          var target=Text("输入和输出已移至其他设备 · 拖回此处恢复",13,"#65748B");target.TextAlignment=TextAlignment.Center;
          stack.Children.Add(new Border{Child=target,CornerRadius=new CornerRadius(12),Background=Brush("#F9FBFE"),Padding=new Thickness(6,14,6,14)});
        }
        card.DragOver+=(s,e)=>{if(audioDrag==null)return;e.Handled=true;e.Effects=Json.Flag(dest,"ready")?DragDropEffects.Move:DragDropEffects.None;card.BorderBrush=Brush("#5B6BD5");};
        card.DragLeave+=delegate{card.BorderBrush=Brush("#DFE5EF");};
        card.Drop+=(s,e)=>{card.BorderBrush=Brush("#DFE5EF");if(audioDrag==null||!Json.Flag(dest,"ready"))return;e.Handled=true;MoveAudio(audioDrag,audioKind,id);};
        audioBody.Children.Add(card);
      }
      audioBody.Children.Add(Text("\n被控时使用独立配置，结束后恢复日常配置。电脑系统声音为同步播放。\n接收麦克风需要 VB-CABLE，会议软件请选择 CABLE Output。",12,"#65748B"));
    }
  }
}
