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

    bool microphonePage;
    void ShowAudio() { ShowAudioLane(false); }
    void ShowAudioLane(bool mic) {
      if(mic && developerOptionsNavigation.Visibility!=Visibility.Visible)return;
      Navigate(mic?developerOptionsNavigation:audioNavigation); HideContent();
      if(audioPage==null || mic!=microphonePage) {
        if(audioPage!=null)((Grid)pageSurface.Child).Children.Remove(audioPage);
        microphonePage=mic;
        audioPage=SimplePage(mic?"麦克风测试":"音频共享",out audioBody);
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
        string grant=kind=="mic"?"microphone":"speaker";
        string label=kind=="mic"?"麦克风接管":"扬声器转发";
        bool on=Json.Flag(row,kind=="mic"?"microphoneGranted":grant);
        if(grant=="microphone"&&!on)menu.Items.Add(AudioItem("仅本次连接允许麦克风接管",()=>
          AudioCall(new {owner=Json.Text(State,"id"),target=Json.Text(row,"id"),grant,enabled=true,once=true})));
        menu.Items.Add(AudioItem((on?"✓ ":"　")+label,()=>GrantAudio(row,grant,label,on)));
        if(kind=="out"&&Json.Flag(row,"legacyPlaybackBlocked"))menu.Items.Add(AudioItem("解除旧版播放限制",()=>GrantAudio(row,"restorePlayback","解除旧版播放限制",false)));
        menu.Items.Add(new Separator());
      }
      if(Json.Flag(row,"ready")){
        if(Json.Text(row,"controller")!="")menu.Items.Add(AudioItem("跟随当前控制端",()=>MoveAudio(row,kind,"follow")));
        foreach(var dest in audioRows.Where(x=>Json.Flag(x,"ready"))){
          var name=Json.Text(dest,"name");string id=Json.Text(dest,"id");
          menu.Items.Add(AudioItem((kind=="mic"?"输入":"输出")+" → "+name,()=>MoveAudio(row,kind,id)));
        }
      }
      if(menu.Items.Count>0)menu.IsOpen=true;
    }
    Canvas AudioDragPreview(Button source,Point grab,TranslateTransform position){
      var layer=new Canvas{IsHitTestVisible=false,ClipToBounds=true};
      Grid.SetRowSpan(layer,audioPage.RowDefinitions.Count);Panel.SetZIndex(layer,100);
      // Mirror the template, so dimming the original button leaves the preview opaque.
      var face=(Visual)VisualTreeHelper.GetChild(source,0);
      var preview=new Border{Width=source.ActualWidth,Height=source.ActualHeight,
        Background=new VisualBrush(face),RenderTransform=position};
      Canvas.SetLeft(preview,-grab.X);Canvas.SetTop(preview,-grab.Y);
      layer.Children.Add(preview);
      return layer;
    }
    Button AudioChip(object row,string kind) {
      string status=Locale.T(Json.Text(row,kind+"Status"));
      string label=Json.Text(row,"name")+(kind=="mic"?" · 输入":" · 输出");
      var button=Button("",()=>AudioMenu(row,kind,false));
      button.Padding=new Thickness(6,5,6,5);button.MinHeight=42;
      button.Background=Brush(kind=="mic"?"#E3F3ED":"#ECEEFC");
      button.Foreground=Brush(kind=="mic"?"#2F8566":"#5B6BD5");button.BorderThickness=new Thickness(0);
      var content=new StackPanel{Orientation=Orientation.Horizontal,HorizontalAlignment=HorizontalAlignment.Center};
      var icon=WindowShell.Glyph("audio-"+kind,18);icon.Margin=new Thickness(0,0,7,0);
      content.Children.Add(icon);
      content.Children.Add(new TextBlock{MaxWidth=132,VerticalAlignment=VerticalAlignment.Center,Text=label+(status==""?"":"\n"+status),TextAlignment=TextAlignment.Center,
        TextTrimming=TextTrimming.CharacterEllipsis,FontSize=13,Foreground=button.Foreground});
      button.Content=content;
      var frame=new FrameworkElementFactory(typeof(Border));frame.SetValue(Border.CornerRadiusProperty,new CornerRadius(28));
      frame.SetValue(Border.BackgroundProperty,button.Background);
      var presenter=new FrameworkElementFactory(typeof(ContentPresenter));
      presenter.SetValue(FrameworkElement.VerticalAlignmentProperty,VerticalAlignment.Center);
      frame.AppendChild(presenter);button.Template=new ControlTemplate(typeof(Button)){VisualTree=frame};
      button.MouseEnter+=delegate{if(audioDrag==null)button.Opacity=0.78;};
      button.MouseLeave+=delegate{if(audioDrag==null)button.Opacity=1;};
      button.ToolTip=label+" "+status;button.Cursor=Cursors.Hand;
      Point start=new Point();bool pressed=false;
      button.PreviewMouseLeftButtonDown+=(s,e)=>{start=e.GetPosition(button);pressed=true;};
      button.PreviewMouseLeftButtonUp+=delegate{pressed=false;};
      button.PreviewMouseMove+=(s,e)=>{
        if(!pressed||e.LeftButton!=MouseButtonState.Pressed||(e.GetPosition(button)-start).Length<6)return;
        pressed=false;button.ReleaseMouseCapture();
        var position=new TranslateTransform();
        var layer=AudioDragPreview(button,start,position);
        audioDrag=row;audioKind=kind;
        try{DragWithPreview(button,audioPage,layer,position,new DataObject("LanLink.Audio",kind));}
        finally{
          audioDrag=null;audioKind=null;button.Opacity=button.IsMouseOver ? 0.78 : 1;
          RefreshAudio();
        }
      };
      return button;
    }
    void RefreshAudio(){
      var rows=(Json.Get(State,"audioRoutes") as IEnumerable??new object[0]).Cast<object>().ToArray();
      var sharing=rows.Where(r=>Json.Flag(r,"micSharing")).Select(r=>Json.Text(r,"name")).ToArray();
      if(developerOptionsNavigation!=null){
        developerOptionsNavigation.ToolTip=sharing.Length==0?null:"麦克风共享中 → "+string.Join("、",sharing);
        developerOptionsNavigation.BorderThickness=new Thickness(sharing.Length==0?0:3,0,0,0);
        developerOptionsNavigation.BorderBrush=Brush("#2F8566");
      }
      if(audioPage==null||audioPage.Visibility!=Visibility.Visible||audioDrag!=null)return;
      bool mic=microphonePage;
      string lane=mic?"mic":"out";
      bool allowed=Json.Flag(Json.Get(State,"permissions"),"microphone");
      var stamp=allowed+new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(rows);
      if(audioStamp==stamp)return;audioStamp=stamp;audioRows=rows;audioBody.Children.Clear();
      if(mic){
        bool testing=rows.Any(r=>Json.Flag(r,"local")&&Json.Flag(r,"microphoneTesting"));
        audioBody.Children.Add(LButton("返回开发者选项",ShowDeveloperOptions));
        audioBody.Children.Add(LText("请在两端开启测试。已有授权和路由会生效，重启应用后测试关闭。",13,"#65748B"));
        audioBody.Children.Add(LButton(testing?"停止麦克风测试":"开启本次麦克风测试",()=>Run(async()=>{
          await Client.Call("developer-microphone",new{enabled=!testing});await Refresh();
        })));
        if(!testing)return;
        audioBody.Children.Add(LButton(allowed?"禁止转发本机麦克风":"允许转发本机麦克风",()=>Run(async()=>{
          await Client.Call("permission-toggle",new{id=Json.Text(State,"id"),permission="microphone",enabled=!allowed});await Refresh();
        })));
      }
      audioBody.Children.Add(LText(mic?"拖动输入气泡选择麦克风来源。点击 ··· 管理麦克风授权。":"拖动气泡选择播放设备。点击 ··· 管理扬声器转发授权。",13,"#65748B"));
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
        if(!mic&&Json.Flag(dest,"speakerRequested")){
          info.Children.Add(Text("对方申请接收本机扬声器声音",12,"#9A6E1F"));
          info.Children.Add(Button("扬声器转发",()=>GrantAudio(dest,"speaker","扬声器转发",false)));
        }else if(!mic&&Json.Get(dest,"canForward") is bool){
          info.Children.Add(Text(Json.Flag(dest,"canForward")?"对方已允许扬声器转发":"对方未允许扬声器转发",12,"#65748B"));
        }
        if(mic&&Json.Flag(dest,"microphoneRequested"))info.Children.Add(Button("麦克风接管",()=>GrantAudio(dest,"microphone","麦克风接管",false)));
        if(mic&&Json.Flag(dest,"microphoneGranted"))info.Children.Add(Text(Json.Flag(dest,"micSharing")?"麦克风共享中":"已允许对方接管本机麦克风",12,"#2F8566"));
        if(mic&&!Json.Flag(dest,"microphoneTesting"))info.Children.Add(LText("对端未开启麦克风测试",12,"#65748B"));
        if(Json.Flag(dest,"ready")&&Json.Text(dest,lane)!=id)
          info.Children.Add(Text((mic?"输入 → ":"输出 → ")+name(Json.Text(dest,lane)),12,"#65748B"));
        DockPanel.SetDock(info,Dock.Left);grid.Children.Add(info);
        var menu=Button("···",()=>AudioMenu(dest,lane,true));menu.Padding=new Thickness(8);menu.BorderThickness=new Thickness(0);menu.VerticalAlignment=VerticalAlignment.Center;menu.ToolTip="选择设备或管理授权";
        DockPanel.SetDock(menu,Dock.Right);grid.Children.Add(menu);
        var stack=new StackPanel{VerticalAlignment=VerticalAlignment.Center};grid.Children.Add(stack);
        foreach(var owner in rows.Where(x=>Json.Flag(x,"ready")).OrderBy(x=>x==dest?0:1)){
          string targetId=Json.Text(owner,lane);
          if(targetId!=id && !(owner==dest&&!rows.Any(x=>Json.Text(x,"id")==targetId)))continue;
          var chip=AudioChip(owner,lane);
          chip.Margin=new Thickness(3,4,8,4);
          stack.Children.Add(chip);
        }
        if(stack.Children.Count==0&&Json.Flag(dest,"ready")){
          var target=Text("已移至其他设备 · 拖回此处恢复",13,"#65748B");target.TextAlignment=TextAlignment.Center;
          stack.Children.Add(new Border{Child=target,CornerRadius=new CornerRadius(12),Background=Brush("#F9FBFE"),Padding=new Thickness(6,14,6,14)});
        }
        card.DragOver+=(s,e)=>{if(audioDrag==null)return;e.Handled=true;e.Effects=Json.Flag(dest,"ready")?DragDropEffects.Move:DragDropEffects.None;card.BorderBrush=Brush(Json.Flag(dest,"ready")?"#5B6BD5":"#DFE5EF");};
        card.DragLeave+=delegate{card.BorderBrush=Brush("#DFE5EF");};
        card.Drop+=(s,e)=>{card.BorderBrush=Brush("#DFE5EF");if(audioDrag==null||!Json.Flag(dest,"ready"))return;e.Handled=true;MoveAudio(audioDrag,audioKind,id);};
        audioBody.Children.Add(card);
      }
      audioBody.Children.Add(LText(mic?"接收远程麦克风时，请在会议软件中选择 LanLink Virtual Microphone。":"转发时原设备静音，停止后恢复原状态。被控时单独保存设置。",12,"#65748B"));
    }
  }
}
