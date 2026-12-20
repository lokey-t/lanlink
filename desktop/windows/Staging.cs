using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Diagnostics;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Microsoft.Win32;
using System.Xml;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace LanLink.Desktop {
  // File transfers and clipboard records share geometry, typography and device placement.
  static class ChatRow {
    public static ComboBox Filter(MainWindow window){
      return new ComboBox{Style=(Style)window.FindResource("SoftChoice"),MinWidth=140,MaxWidth=190,Margin=new Thickness(6,0,8,0),VerticalAlignment=VerticalAlignment.Center};
    }
    public static void Populate(ComboBox box,IEnumerable<string> names){
      var items=new[]{Locale.T("全部设备")}.Concat(names.Where(n=>n!="").Distinct().OrderBy(n=>n)).ToArray();
      if(box.Items.Cast<string>().SequenceEqual(items))return;
      string current=box.SelectedItem as string;
      box.ItemsSource=items;box.SelectedIndex=Math.Max(0,Array.IndexOf(items,current));
    }
    public static Grid Wrap(FrameworkElement content,TextBlock meta,bool mine,bool phone){
      var side=mine?HorizontalAlignment.Right:HorizontalAlignment.Left;
      var row=new Grid{Margin=new Thickness(0,0,8,16)};
      var avatar=new Border{Background=MainWindow.Brush("#ECEEFC"),Width=36,Height=36,CornerRadius=new CornerRadius(18),
        HorizontalAlignment=side,VerticalAlignment=VerticalAlignment.Top,Margin=new Thickness(0,23,0,0),Child=MainWindow.DeviceGlyph(new Device{Platform=phone?"android":"win32"},20)};
      row.Children.Add(avatar);
      var group=new StackPanel{HorizontalAlignment=side,MaxWidth=500,Margin=new Thickness(mine?24:46,0,mine?46:24,0)};
      meta.HorizontalAlignment=side;meta.Margin=new Thickness(4,0,4,5);group.Children.Add(meta);
      group.Children.Add(new Border{Background=MainWindow.Brush(mine?"#ECEEFC":"#FFFFFF"),BorderBrush=MainWindow.Brush(mine?"#C7CDF2":"#DFE5EF"),
        BorderThickness=new Thickness(1),CornerRadius=new CornerRadius(mine?16:5,mine?5:16,16,16),Padding=new Thickness(16,12,16,12),Child=content});
      row.SizeChanged+=(s,e)=>group.Width=Math.Max(0,Math.Min(500,e.NewSize.Width-70));
      row.Children.Add(group);return row;
    }
    public static FrameworkElement Marquee(TextBlock label,bool center=false){
      label.TextWrapping=TextWrapping.NoWrap;label.TextTrimming=TextTrimming.None;
      var host=new Canvas{ClipToBounds=true,Height=24,ToolTip=label.Text};
      var offset=new TranslateTransform();label.RenderTransform=offset;host.Children.Add(label);
      Action layout=delegate{
        offset.BeginAnimation(TranslateTransform.XProperty,null);
        double delta=label.ActualWidth-host.ActualWidth;
        offset.X=center&&delta<0?-delta/2:0;
        if(delta>1&&host.IsLoaded&&host.IsVisible){
          var motion=new DoubleAnimation(0,-delta,TimeSpan.FromSeconds(Math.Max(2,delta/40))){BeginTime=TimeSpan.FromSeconds(1),AutoReverse=true,RepeatBehavior=RepeatBehavior.Forever};
          offset.BeginAnimation(TranslateTransform.XProperty,motion);
        }
      };
      host.SizeChanged+=delegate{layout();};label.SizeChanged+=delegate{layout();};
      host.IsVisibleChanged+=delegate{layout();};host.Loaded+=delegate{layout();};
      host.Unloaded+=delegate{offset.BeginAnimation(TranslateTransform.XProperty,null);};
      return host;
    }
    public static void Compact(Button b){
      b.Padding=new Thickness(9,4,9,4);b.MinWidth=0;b.MinHeight=30;b.FontSize=12;b.Margin=new Thickness(0,4,6,0);
    }
    public static string Time(double ms){
      var date=new DateTime(1970,1,1,0,0,0,DateTimeKind.Utc).AddMilliseconds(ms).ToLocalTime();
      return date.ToString(date.Date==DateTime.Today?"HH:mm":"MM-dd HH:mm");
    }
  }

  public sealed class StagingPage : Grid {
    readonly MainWindow main;
    readonly WrapPanel tiles=new WrapPanel{Visibility=Visibility.Collapsed};
    readonly HashSet<StageCard> selection=new HashSet<StageCard>();
    readonly ScrollViewer scroll;
    readonly Button toggle,remove,clear,refresh;
    readonly TextBlock heading;
    readonly Border drop;
    bool local;
    string last="";
    static readonly Dictionary<string,DrawingImage> icons=LoadIcons();
    static Dictionary<string,DrawingImage> LoadIcons(){
      var map=new Dictionary<string,DrawingImage>();
      var xml=new XmlDocument{XmlResolver=null};
      xml.Load(Path.Combine(MainWindow.Root,"src/assets/file-icons.svg"));
      foreach(XmlElement symbol in xml.GetElementsByTagName("symbol")){
        var drawing=new DrawingGroup();
        drawing.Children.Add(new GeometryDrawing(Brushes.Transparent,null,new RectangleGeometry(new Rect(0,0,48,48))));
        foreach(XmlElement layer in symbol.GetElementsByTagName("path"))
          drawing.Children.Add(new GeometryDrawing((Brush)new BrushConverter().ConvertFromString(layer.GetAttribute("fill")),null,Geometry.Parse(layer.GetAttribute("d"))));
        var icon=new DrawingImage(drawing);icon.Freeze();
        foreach(string ext in symbol.GetAttribute("data-ext").Split(' '))map[ext]=icon;
      }
      return map;
    }
    static Image Icon(object row,double size){
      string ext=Json.Text(row,"type")=="folder"?"folder":Path.GetExtension(Json.Text(row,"name")).TrimStart('.').ToLowerInvariant();
      return new Image{Source=icons[icons.ContainsKey(ext)?ext:"default"],Width=size,Height=size};
    }
    readonly StackPanel list=new StackPanel();
    readonly ComboBox filter;
    readonly TextBlock status=MainWindow.Text("",12,"#C04A5C"),empty=MainWindow.LText("暂存区是空的，其他设备发送的文件会出现在这里。",14,"#65748B");
    readonly Dictionary<string,StageCard> cards=new Dictionary<string,StageCard>();
    bool loading,preview;
    public int RowCount {get{return cards.Values.Count(c=>!c.Sending&&!c.Hidden);}}
    public void SetPreview(object data){preview=true;Display(data);}
    internal void VerifyFailedPreview(){
      var failed=cards["out:preview-error"];var ready=cards["out:preview-out"];
      if(Math.Abs(failed.Bubble.ActualHeight-ready.Bubble.ActualHeight)>1||failed.Actions.Children.Count!=2||
         failed.Actions.Children.OfType<Button>().Any(b=>!(b.Content is Viewbox)||ToolTipService.GetInitialShowDelay(b)!=5000))
        throw new Exception("Failed transfer must keep standard bubble size and delayed icon descriptions");
    }
    sealed class StageCard {
      public ReceiveFill Fill; public Button Cancel; public Grid View; public ProgressBar Bar; public TextBlock Name,Progress,Info,Error,Meta;
      public Border Bubble,Tile; public StackPanel Actions;public object Data;public string State,Peer,LocalError="";
      public bool Busy,Sending,Hidden; public double Created;
    }
    // Paint in normalized coordinates so the border clips both the fill and the light to its corners.
    sealed class ReceiveFill {
      readonly Border bubble;
      readonly Brush original;
      readonly RectangleGeometry clip=new RectangleGeometry();
      readonly TranslateTransform sweep=new TranslateTransform();
      readonly DrawingBrush background;
      double target=-1;
      public ReceiveFill(Border view){
        bubble=view;original=view.Background;
        var bounds=new RectangleGeometry(new Rect(0,0,1,1));
        var layers=new DrawingGroup();
        layers.Children.Add(new GeometryDrawing(original,null,bounds));
        var fill=new DrawingGroup{ClipGeometry=clip};
        fill.Children.Add(new GeometryDrawing(MainWindow.Brush("#E1E4FA"),null,bounds));
        var light=new LinearGradientBrush{StartPoint=new Point(0,0),EndPoint=new Point(1,0)};
        light.GradientStops.Add(new GradientStop(Colors.Transparent,0));
        light.GradientStops.Add(new GradientStop(Color.FromArgb(135,255,255,255),.72));
        light.GradientStops.Add(new GradientStop(Colors.Transparent,1));
        var beam=new RectangleGeometry(new Rect(0,0,.32,1)){Transform=sweep};
        fill.Children.Add(new GeometryDrawing(light,null,beam));
        layers.Children.Add(fill);
        background=new DrawingBrush(layers){ViewboxUnits=BrushMappingMode.Absolute,Viewbox=new Rect(0,0,1,1),Stretch=Stretch.Fill};
        bubble.IsVisibleChanged+=VisibilityChanged;
      }
      void VisibilityChanged(object sender,DependencyPropertyChangedEventArgs e){Animate();}
      void Animate(){
        sweep.BeginAnimation(TranslateTransform.XProperty,null);
        if(bubble.IsVisible&&SystemParameters.ClientAreaAnimation){
          sweep.BeginAnimation(TranslateTransform.XProperty,new DoubleAnimation(-.32,1.02,TimeSpan.FromSeconds(1.65)){RepeatBehavior=RepeatBehavior.Forever});
        }
      }
      public void Set(double fraction){
        if(fraction==target)return;
        var rect=new Rect(0,0,fraction,1);
        var prior=clip.Rect;
        clip.BeginAnimation(RectangleGeometry.RectProperty,null);
        clip.Rect=rect;
        if(target<0){bubble.Background=background;Animate();}
        else if(fraction>target&&SystemParameters.ClientAreaAnimation)
          clip.BeginAnimation(RectangleGeometry.RectProperty,new RectAnimation(prior,rect,TimeSpan.FromMilliseconds(260)){FillBehavior=FillBehavior.Stop});
        target=fraction;
      }
      public void Stop(){
        bubble.IsVisibleChanged-=VisibilityChanged;
        sweep.BeginAnimation(TranslateTransform.XProperty,null);
        bubble.Background=original;
      }
    }
    static readonly Dictionary<string,Geometry> actionPaths=LoadActions();
    static Dictionary<string,Geometry> LoadActions(){
      var paths=new Dictionary<string,Geometry>();
      var xml=new XmlDocument{XmlResolver=null};
      xml.Load(Path.Combine(MainWindow.Root,"src/assets/stage-actions.svg"));
      foreach(XmlElement symbol in xml.GetElementsByTagName("symbol")){
        var geometry=Geometry.Parse(symbol["path"].GetAttribute("d"));geometry.Freeze();
        paths[symbol.GetAttribute("id")]=geometry;
      }
      return paths;
    }
    static void SetAction(Button button,string key,string title){
      var glyph=new System.Windows.Shapes.Path{Width=24,Height=24,Data=actionPaths[key],
        Stroke=MainWindow.Brush(key=="delete"||key=="clear"?"#C04A5C":key=="cancel"?"#65748B":"#5B6BD5"),
        StrokeThickness=2,StrokeLineJoin=PenLineJoin.Round,StrokeStartLineCap=PenLineCap.Round,StrokeEndLineCap=PenLineCap.Round};
      button.Content=new Viewbox{Width=20,Height=20,Child=glyph,IsHitTestVisible=false};
      button.ToolTip=Locale.T(title);
      ToolTipService.SetInitialShowDelay(button,5000);ToolTipService.SetBetweenShowDelay(button,0);
      ToolTipService.SetShowOnDisabled(button,true);
      System.Windows.Automation.AutomationProperties.SetName(button,Locale.T(title));
    }
    static Button StageButton(string key,string title,Action click,bool compact=false){
      var button=MainWindow.Button("",click);
      button.Padding=new Thickness(0);button.MinWidth=button.MinHeight=0;
      button.Width=button.Height=compact?34:40;
      if(compact){button.Background=Brushes.Transparent;button.BorderThickness=new Thickness(0);}
      SetAction(button,key,title);
      return button;
    }
    internal static Button AttachBottom(Grid page,ScrollViewer viewer,Func<bool> enabled){
      var button=StageButton("down","回到底部",viewer.ScrollToBottom);
      button.Background=MainWindow.Brush("#FFFFFF");button.BorderBrush=MainWindow.Brush("#C7CDF2");
      button.VerticalAlignment=VerticalAlignment.Bottom;button.HorizontalAlignment=HorizontalAlignment.Right;
      button.Margin=new Thickness(0,0,24,14);button.Visibility=Visibility.Collapsed;
      button.Effect=new System.Windows.Media.Effects.DropShadowEffect{BlurRadius=10,ShadowDepth=2,Opacity=.16};
      System.Windows.Automation.AutomationProperties.SetAutomationId(button,"chatBottom");
      Grid.SetRow(button,Grid.GetRow(viewer));page.Children.Add(button);
      Action update=()=>button.Visibility=enabled()&&viewer.ScrollableHeight-viewer.VerticalOffset>36?Visibility.Visible:Visibility.Collapsed;
      viewer.ScrollChanged+=delegate{update();};
      viewer.IsVisibleChanged+=delegate{update();};
      return button;
    }
    readonly Button bottomButton;
    public StagingPage(MainWindow owner){
      main=owner;filter=ChatRow.Filter(owner);
      RowDefinitions.Add(new RowDefinition{Height=GridLength.Auto});RowDefinitions.Add(new RowDefinition());
      RowDefinitions.Add(new RowDefinition{Height=GridLength.Auto});
      var top=new DockPanel{Margin=new Thickness(0,0,0,14)};
      refresh=StageButton("refresh","刷新",()=>main.Run(Refresh));
      toggle=StageButton("folder","本机暂存文件",()=>SetLocal(!local));
      remove=StageButton("delete","删除",()=>main.Run(()=>Delete(selection.ToArray(),false)));
      clear=StageButton("clear","移除全部",()=>main.Run(()=>Delete(LocalFiles(),true)));
      remove.Visibility=clear.Visibility=Visibility.Collapsed;
      foreach(var b in new[]{toggle,refresh,remove,clear}){DockPanel.SetDock(b,Dock.Right);b.Margin=new Thickness(4,0,0,0);top.Children.Add(b);}
      PreviewKeyDown+=(s,e)=>{if(e.Key==Key.Escape){selection.Clear();FilterRows();}else if(e.Key==Key.Delete&&selection.Count>0)main.Run(()=>Delete(selection.ToArray(),false));};
      DockPanel.SetDock(filter,Dock.Right);top.Children.Add(filter);filter.SelectionChanged+=delegate{selection.Clear();FilterRows();Bottom();};
      var title=new StackPanel();heading=MainWindow.LText("暂存文件",26);title.Children.Add(heading);status.Visibility=Visibility.Collapsed;
      status.TextWrapping=TextWrapping.Wrap;title.Children.Add(status);top.Children.Add(title);Children.Add(top);
      var body=new StackPanel();body.Children.Add(list);body.Children.Add(tiles);empty.TextWrapping=TextWrapping.Wrap;body.Children.Add(empty);
      scroll=new ScrollViewer{Content=body,VerticalScrollBarVisibility=ScrollBarVisibility.Auto};SetRow(scroll,1);Children.Add(scroll);
      bottomButton=AttachBottom(this,scroll,()=>!local);
      var send=StageButton("send","发送文件",delegate{
        var picker=new OpenFileDialog{Multiselect=true};
        if(picker.ShowDialog(main)==true)main.ShareFromStaging(picker.FileNames);
      });
      send.Background=MainWindow.Brush("#ECEEFC");
      var footer=new DockPanel();DockPanel.SetDock(send,Dock.Right);footer.Children.Add(send);
      footer.Children.Add((UIElement)WindowShell.Label("拖入文件或文件夹","upload"));
      drop=new Border{CornerRadius=new CornerRadius(16),Padding=new Thickness(16,8,10,8),Margin=new Thickness(0,10,0,0),
        Background=MainWindow.Brush("#FFFFFF"),BorderBrush=MainWindow.Brush("#C7CDF2"),BorderThickness=new Thickness(1),Child=footer,AllowDrop=true};
      drop.DragOver+=(s,e)=>{e.Handled=true;e.Effects=e.Data.GetDataPresent(DataFormats.FileDrop)?DragDropEffects.Copy:DragDropEffects.None;};
      drop.Drop+=(s,e)=>{e.Handled=true;var paths=e.Data.GetData(DataFormats.FileDrop) as string[];if(paths!=null&&paths.Length>0)main.ShareFromStaging(paths);};
      SetRow(drop,2);Children.Add(drop);
    }
    public static string Size(double size){return size<1024?size+" B":size<1048576?(size/1024).ToString("0.0")+" KB":size<1073741824?(size/1048576).ToString("0.0")+" MB":(size/1073741824).ToString("0.00")+" GB";}
    public async Task Refresh(){
      if(loading||preview)return;loading=true;
      try{var data=await main.Client.Call("stage-list");if(!preview){status.Visibility=Visibility.Collapsed;Display(data);}}
      catch(Exception ex){status.Visibility=Visibility.Visible;status.Text=MainWindow.DisplayError(ex.Message)+Locale.T(" 点击刷新重试。");}
      finally{loading=false;}
    }
    void Bottom(){Dispatcher.BeginInvoke(DispatcherPriority.Loaded,new Action(()=>{if(!local){scroll.UpdateLayout();scroll.ScrollToBottom();}}));}
    StageCard[] LocalFiles(){return cards.Values.Where(x=>!x.Sending&&x.State=="ready").OrderByDescending(x=>x.Created).ToArray();}
    public void SetLocal(bool value){
      local=value;selection.Clear();
      heading.Text=Locale.T(local?"本机暂存文件":"暂存文件");
      SetAction(toggle,local?"back":"folder",local?"返回":"本机暂存文件");
      list.Visibility=drop.Visibility=filter.Visibility=local?Visibility.Collapsed:Visibility.Visible;
      tiles.Visibility=clear.Visibility=local?Visibility.Visible:Visibility.Collapsed;
      FilterRows();bottomButton.Visibility=Visibility.Collapsed;if(local)scroll.ScrollToTop();else Bottom();
    }
    void FilterRows(){
      int count=0;
      foreach(var c in cards.Values){
        bool show=!c.Hidden&&(filter.SelectedIndex<=0||c.Peer==(string)filter.SelectedItem);
        c.View.Visibility=show?Visibility.Visible:Visibility.Collapsed;
        if(show)count++;if(!show||!Removable(c))selection.Remove(c);
        c.Bubble.BorderBrush=MainWindow.Brush(selection.Contains(c)?"#5B6BD5":c.Sending?"#C7CDF2":"#DFE5EF");
        c.Bubble.BorderThickness=new Thickness(selection.Contains(c)?2:1);
      }
      if(local){
        var items=LocalFiles();count=items.Length;clear.IsEnabled=count>0;
        if(!tiles.Children.Cast<UIElement>().SequenceEqual(items.Select(x=>x.Tile))){
          tiles.Children.Clear();
          foreach(var c in items)tiles.Children.Add(c.Tile??(c.Tile=Tile(c)));
        }
      }
      remove.Visibility=selection.Count>0?Visibility.Visible:Visibility.Collapsed;
      refresh.Visibility=selection.Count>0?Visibility.Collapsed:Visibility.Visible;
      empty.Visibility=count==0?Visibility.Visible:Visibility.Collapsed;
    }
    public void Display(object data){
      var seen=new HashSet<string>();
      foreach(bool sending in new[]{false,true}){
        foreach(var row in Json.Get(data,sending?"outgoing":"files") as IEnumerable??new object[0]){
          string id=Json.Text(row,"id"),key=(sending?"out:":"in:")+id;seen.Add(key);
          StageCard card;
          if(!cards.TryGetValue(key,out card))cards.Add(key,card=MakeCard(row,sending));
          UpdateCard(card,row,id);
        }
      }
      foreach(var key in cards.Keys.Where(k=>!seen.Contains(k)&&!cards[k].Busy).ToArray()){
        if(cards[key].Fill!=null)cards[key].Fill.Stop();
        selection.Remove(cards[key]);list.Children.Remove(cards[key].View);cards.Remove(key);
      }
      int i=0;
      foreach(var card in cards.Values.OrderBy(c=>c.Created)){
        if(list.Children.Count<=i||list.Children[i]!=card.View){
          list.Children.Remove(card.View);list.Children.Insert(i,card.View);
        }
        i++;
      }
      ChatRow.Populate(filter,cards.Values.Where(c=>!c.Hidden).Select(c=>c.Peer));FilterRows();
      string newest=cards.Values.Where(x=>!x.Hidden).Select(x=>x.Created).DefaultIfEmpty().Max().ToString();
      if(last!=newest&&(last==""||scroll.ScrollableHeight-scroll.VerticalOffset<=36)){scroll.UpdateLayout();Bottom();}
      last=newest;
    }
    StageCard MakeCard(object row,bool sending){
      var c=new StageCard{Sending=sending,Name=MainWindow.Text(Json.Text(row,"name"),15),Progress=MainWindow.Text("",12,"#5B6BD5"),
        Info=MainWindow.Text("",12,"#65748B"),Meta=MainWindow.Text("",12,"#65748B"),Error=MainWindow.Text("",12,"#C04A5C"),Actions=new StackPanel{Orientation=Orientation.Horizontal,VerticalAlignment=VerticalAlignment.Center}};
      c.Name.TextWrapping=TextWrapping.Wrap;c.Name.FontWeight=FontWeights.SemiBold;
      var stack=new StackPanel();var head=new DockPanel();
      var icon=Icon(row,46);icon.Margin=new Thickness(0,0,12,0);head.Children.Add(icon);
      c.Cancel=StageButton("cancel","取消传输",()=>main.Run(()=>Perform(c,()=>main.Client.Call("stage-cancel",new{id=Json.Text(c.Data,"id")}))),true);
      DockPanel.SetDock(c.Cancel,Dock.Right);head.Children.Add(c.Cancel);
      DockPanel.SetDock(c.Actions,Dock.Right);head.Children.Add(c.Actions);
      var labels=new StackPanel{VerticalAlignment=VerticalAlignment.Center};
      labels.Children.Add(ChatRow.Marquee(c.Name));c.Progress.Margin=new Thickness(0,4,0,0);labels.Children.Add(c.Progress);
      head.Children.Add(labels);stack.Children.Add(head);
      c.Bar=new ProgressBar{BorderThickness=new Thickness(0),Height=7,Maximum=1,Margin=new Thickness(0,10,0,0),Foreground=MainWindow.Brush("#5B6BD5"),Background=MainWindow.Brush("#DFE5EF")};
      stack.Children.Add(c.Bar);c.Info.TextWrapping=TextWrapping.Wrap;c.Info.Margin=new Thickness(0,6,0,0);stack.Children.Add(c.Info);
      c.Error.TextWrapping=TextWrapping.Wrap;stack.Children.Add(c.Error);
      c.View=ChatRow.Wrap(stack,c.Meta,sending,!sending&&main.IsPhone(Json.Text(row,"source")));
      c.Bubble=(Border)stack.Parent;BindFile(c.Bubble,c,false);return c;
    }
    void UpdateCard(StageCard c,object row,string id){
      c.Data=row;c.Hidden=true.Equals(Json.Get(row,"hidden"));c.Created=Json.Number(row,"created",0);c.Peer=Json.Text(row,c.Sending?"targetName":"sourceName");
      c.Meta.Text=(c.Sending?Locale.T("本机")+" → ":"")+c.Peer+"   "+ChatRow.Time(c.Created);
      string state=Json.Text(row,"state");bool active=state=="sending"||state=="receiving";
      double size=Json.Number(row,"size",0),done=Json.Number(row,"received",0),rate=Json.Number(row,"bytesPerSecond",0);
      bool receiving=state=="receiving";
      c.Cancel.Visibility=receiving?Visibility.Visible:Visibility.Collapsed;
      c.Bar.Visibility=c.Info.Visibility=state=="sending"?Visibility.Visible:Visibility.Collapsed;
      c.Bar.IsIndeterminate=active&&(size<=0||(c.Sending&&done==0));
      c.Bar.Value=Math.Min(1,Math.Max(0,done/Math.Max(1,size)));
      string label=Locale.T(UiText.TransferState(state,c.Sending,done,size));
      if(active&&!c.Bar.IsIndeterminate)label=Locale.T(c.Sending?"发送中 · ":"传输中 · ")+(100*c.Bar.Value).ToString("0")+"%";
      if(receiving){
        if(c.Fill==null)c.Fill=new ReceiveFill(c.Bubble);
        c.Fill.Set(size>0?c.Bar.Value:0);
      }else if(c.Fill!=null){c.Fill.Stop();c.Fill=null;}
      c.Progress.Text=(active?"":Size(size)+"   ·   ")+label;
      c.Progress.Foreground=MainWindow.Brush(state=="ready"||state=="completed"?"#2F8566":state=="failed"?"#C04A5C":"#5B6BD5");
      c.Info.Text=c.Bar.IsIndeterminate?Size(size):Size(done)+" / "+Size(size);
      if(rate>0&&done<size)c.Info.Text+="    "+Size(rate)+"/s  ·  "+Locale.Format("剩余 {0} 秒",Math.Ceiling((size-done)/rate).ToString());
      if(receiving){
        c.Progress.Text+="   ·   "+c.Info.Text;
        c.Progress.ToolTip=c.Progress.Text;
        c.Progress.Foreground=MainWindow.Brush("#202C43");
      }else c.Progress.ToolTip=null;
      if(!c.Busy){
        if(c.State!=state){c.State=state;c.LocalError="";BuildActions(c,id,c.Sending);}
        c.Error.Text=c.LocalError!=""?c.LocalError:MainWindow.DisplayErrorOrEmpty(Json.Text(row,"error"));
        c.Error.Visibility=c.Error.Text==""||state=="failed"?Visibility.Collapsed:Visibility.Visible;
        if(state=="failed"&&c.Error.Text!=""){
          c.Progress.Text+="   ·   "+c.Error.Text.Replace("\r"," ").Replace("\n"," ");
          c.Progress.ToolTip=c.Error.Text;
        }
      }
    }
    Button ActionButton(StageCard card,string title,Func<Task> action){string key=title=="开始传输"?"start":title.StartsWith("取消")?"cancel":"retry";
      var button=StageButton(key,title,()=>main.Run(()=>Perform(card,action)),true);card.Actions.Children.Add(button);return button;}
    async Task Perform(StageCard card,Func<Task> action){if(card.Busy)return;card.Busy=true;card.Actions.IsEnabled=false;card.LocalError="";card.Error.Text="";try{await action();}catch(Exception ex){card.LocalError=MainWindow.DisplayError(ex.Message);if(card.State=="failed"){card.Progress.ToolTip=card.LocalError;main.NotifyTransient(card.LocalError);}
      else{card.Error.Text=card.LocalError;card.Error.Visibility=Visibility.Visible;}}finally{card.Busy=false;card.Actions.IsEnabled=true;}await Refresh();}
    void BuildActions(StageCard card,string id,bool sending){
      card.Actions.Children.Clear();string state=card.State;
      if(sending){
        if(state=="failed"||state=="cancelled"||state=="canceled")ActionButton(card,"重新发送",async()=>{var result=await main.Client.Call("stage-outgoing-retry",new{id=id});main.NotifyTransient(Json.Text(result,"message"));});
        if(state!="ready" && state!="complete" && state!="completed" && state!="cancelled" && state!="canceled")ActionButton(card,"取消发送",async()=>{await main.Client.Call("stage-outgoing-cancel",new{id=id});main.NotifyTransient(Locale.T("已取消发送，其他任务继续。"));});
        return;
      }
      if(state=="ready"||state=="receiving")return;
      if(state=="queued")ActionButton(card,"取消传输",async()=>{await main.Client.Call("stage-cancel",new{id=id});main.NotifyTransient(Locale.T("已取消传输，可稍后重试；其他任务继续。"));});
      else ActionButton(card,state=="pending"?"开始传输":"重新传输",async()=>{var result=await main.Client.Call("stage-start",new{id=id});main.NotifyTransient(Json.Text(result,"message"));});
    }
    Border Tile(StageCard card){
      var panel=new StackPanel();
      panel.Children.Add(Icon(card.Data,56));
      var name=MainWindow.Text(card.Name.Text,14);name.Margin=new Thickness(0,3,0,0);
      panel.Children.Add(ChatRow.Marquee(name,true));
      var date=MainWindow.Text(new DateTime(1970,1,1,0,0,0,DateTimeKind.Utc).AddMilliseconds(card.Created).ToLocalTime().ToString("yyyy-MM-dd"),12,"#65748B");
      date.HorizontalAlignment=HorizontalAlignment.Center;panel.Children.Add(date);
      var tile=new Border{Width=146,Padding=new Thickness(10,14,10,14),Margin=new Thickness(0,0,12,12),CornerRadius=new CornerRadius(16),Background=MainWindow.Brush("#FFFFFF"),Child=panel};
      BindFile(tile,card,true);return tile;
    }
    static bool Available(StageCard c){return c.Sending||c.State=="ready";}
    static bool Removable(StageCard c){return c.State!="receiving"&&c.State!="sending"&&c.State!="queued";}
    void SelectCard(StageCard c){
      if(!Removable(c))return;
      if(!selection.Add(c))selection.Remove(c);
      Focusable=true;Focus();FilterRows();
    }
    void BindFile(Border view,StageCard card,bool grid){
      var timer=new DispatcherTimer{Interval=TimeSpan.FromMilliseconds(550)};
      Point start=new Point();bool pressed=false;
      Action release=delegate{pressed=false;timer.Stop();if(view.IsMouseCaptured)view.ReleaseMouseCapture();};
      timer.Tick+=delegate{release();SelectCard(card);};
      view.LostMouseCapture+=delegate{pressed=false;timer.Stop();};
      view.MouseLeftButtonDown+=(s,e)=>{
        if(card.Busy||e.Handled)return;
        start=e.GetPosition(view);pressed=view.CaptureMouse();
        if(pressed&&!grid&&Removable(card))timer.Start();
        e.Handled=true;
      };
      view.MouseLeftButtonUp+=(s,e)=>{
        if(!pressed)return;
        release();e.Handled=true;
        if(!view.IsMouseOver||e.ClickCount>1)return;
        if(!grid&&selection.Count>0)SelectCard(card);
        else if(Available(card))main.Run(()=>FileAction(card,"打开"));
      };
      view.MouseMove+=(s,e)=>{
        if(!pressed||(e.GetPosition(view)-start).Length<6)return;
        release();if(Available(card)&&selection.Count==0)main.Run(()=>Drag(view,card,grid));
      };
      view.MouseRightButtonUp+=(s,e)=>{
        e.Handled=true;
        var menu=new ContextMenu{PlacementTarget=view};
        foreach(string label in new[]{"打开","另存为","删除","在文件夹中显示","属性"}){
          var item=new MenuItem{Header=Locale.T(label),IsEnabled=label=="删除"?Removable(card):Available(card)};
          item.Click+=delegate{main.Run(()=>label=="删除"?Delete(new[]{card},grid):FileAction(card,label));};
          menu.Items.Add(item);
        }
        menu.IsOpen=true;
      };
    }
    async Task<string> Resolve(StageCard card){
      var result=await main.Client.Call("stage-path",new{id=Json.Text(card.Data,"id"),sending=card.Sending});
      string path=Json.Text(result,"path");
      if(!Path.IsPathRooted(path)||(!File.Exists(path)&&!Directory.Exists(path)))throw new FileNotFoundException(Locale.T("暂存文件不存在"));
      return path;
    }
    async Task Drag(Border view,StageCard card,bool grid){
      string path=await Resolve(card);
      if(Mouse.LeftButton!=MouseButtonState.Pressed||!view.IsVisible)return;
      var effect=DragDrop.DoDragDrop(view,new DataObject(DataFormats.FileDrop,new[]{path}),grid?DragDropEffects.Move:DragDropEffects.Copy);
      // Explorer can report None after an optimized move. The service verifies the original is gone.
      if(grid&&(effect==DragDropEffects.Move||!File.Exists(path)&&!Directory.Exists(path))){
        await main.Client.Call("stage-finish-move",new{id=Json.Text(card.Data,"id")});await Refresh();
      }
    }
    async Task FileAction(StageCard card,string label){
      if(label=="另存为"){await SaveTo(card,Json.Text(card.Data,"id"));return;}
      string path=await Resolve(card);
      if(label=="在文件夹中显示")Process.Start(new ProcessStartInfo("explorer.exe","/select,\""+path+"\""){UseShellExecute=true});
      else if(label=="属性"){
        var info=new FileInfo(path);
        MessageBox.Show(main,card.Name.Text+"\n"+Size(Json.Number(card.Data,"size",0))+"\n"+info.LastWriteTime+"\n"+path,Locale.T("属性"));
      }else{
        if(!Directory.Exists(path)&&!System.Text.RegularExpressions.Regex.IsMatch(path,@"\.(pdf|txt|jpg|jpeg|png|gif|bmp|webp|mp3|mp4|mov|wav|flac|mkv|zip|7z|rar|docx|xlsx|pptx)$",System.Text.RegularExpressions.RegexOptions.IgnoreCase)
          &&!main.Confirm(main,Locale.T("打开"),Locale.T("仅打开来自可信来源的文件。")+"\n"+card.Name.Text))return;
        Process.Start(new ProcessStartInfo(path){UseShellExecute=true});
      }
    }
    async Task Delete(StageCard[] items,bool grid){
      if(items.Length==0||items.Any(x=>!Removable(x)))return;
      var requests=items.Select(x=>new{id=Json.Text(x.Data,"id"),sending=x.Sending,expected=x.State}).ToArray();
      bool erase=grid;
      string title=Locale.T("删除")+" ("+items.Length+")";
      if(grid){
        if(!main.Confirm(main,title,Locale.T("永久删除所选本机暂存文件？此操作无法撤销。")))return;
      }else if(requests.Any(x=>!x.sending&&x.expected=="ready")){
        var choice=MessageBox.Show(main,Locale.T("是否同时删除本机暂存文件？选择“否”仅删除记录，发送方原件不受影响。"),title,MessageBoxButton.YesNoCancel,MessageBoxImage.Warning,MessageBoxResult.Cancel);
        if(choice==MessageBoxResult.Cancel)return;
        erase=choice==MessageBoxResult.Yes;
      }else if(!main.Confirm(main,title,Locale.T("删除所选记录？发送方原件不受影响。")))return;
      try{
        foreach(var request in requests)
          await main.Client.Call(request.sending?"stage-outgoing-remove":!erase&&request.expected=="ready"?"stage-hide":"stage-remove",request);
      }finally{selection.Clear();main.Run(Refresh);}
    }
    sealed class FolderOwner : System.Windows.Forms.IWin32Window { public IntPtr Handle { get; private set; } public FolderOwner(Window window){Handle=new System.Windows.Interop.WindowInteropHelper(window).Handle;} }
    async Task SaveTo(StageCard card,string id){
      string destination;
      if(Json.Text(card.Data,"type")=="folder"){
        using(var picker=new System.Windows.Forms.FolderBrowserDialog{Description=Locale.T("选择保存文件夹的位置；已有同名文件夹时将保留暂存副本。"),ShowNewFolderButton=true}){if(picker.ShowDialog(new FolderOwner(main))!=System.Windows.Forms.DialogResult.OK)return;destination=Path.Combine(picker.SelectedPath,Json.Text(card.Data,"name"));}
      }else{var picker=new SaveFileDialog{Title=Locale.T("保存暂存文件（不覆盖已有文件）"),FileName=Json.Text(card.Data,"name"),OverwritePrompt=false,CheckPathExists=true,AddExtension=false};if(picker.ShowDialog(main)!=true)return;destination=picker.FileName;}
      if(card.Sending){
        await main.Client.Call("stage-copy-original",new{id=id,destination=destination});
        main.NotifyTransient(Locale.T("已保存到 ")+destination);return;
      }
      var result=await main.Client.Call("stage-save",new{id=id,destination=destination});string saved=Json.Text(result,"path");main.NotifyTransient(Locale.T("已保存到 ")+(saved==""?destination:saved)+Locale.T("，并移出暂存区。"));
    }
  }
  public sealed class FileShareWindow : Window {
    public FileShareWindow(MainWindow main,string[] files,IEnumerable<Device> devices){
      Title=Locale.T("分享文件 · LanLink");Owner=main;Width=420;Height=440;MinWidth=360;MinHeight=300;WindowStartupLocation=WindowStartupLocation.CenterOwner;Background=MainWindow.Brush("#F7F8FB");Resources=main.Resources;
      var body=new StackPanel{Margin=new Thickness(24)};body.Children.Add(MainWindow.LText("发送到设备",24));var summary=MainWindow.Text(files.Length==1?Path.GetFileName(files[0]):files.Length+Locale.T(" 个文件或文件夹"),13,"#65748B");summary.Margin=new Thickness(0,12,0,20);body.Children.Add(summary);
      var targets=new StackPanel();body.Children.Add(targets);var status=MainWindow.Text("",12,"#C04A5C");status.Visibility=Visibility.Collapsed;status.TextWrapping=TextWrapping.Wrap;body.Children.Add(status);bool any=false,busy=false;
      foreach(var device in devices.Where(d=>d.Online&&!d.Local)){any=true;var d=device;var send=MainWindow.Button(d.Name+"   →",delegate{});send.Click+=async delegate{if(busy)return;busy=true;targets.IsEnabled=false;status.Visibility=Visibility.Visible;status.Text=Locale.T("正在准备发送到“")+d.Name+"”…";try{await main.PrepareFileShare(d,files);Close();}catch(Exception ex){status.Visibility=Visibility.Visible;status.Text=MainWindow.DisplayError(ex.Message);busy=false;targets.IsEnabled=true;}};send.HorizontalContentAlignment=HorizontalAlignment.Left;send.Margin=new Thickness(0,0,0,12);targets.Children.Add(send);}
      if(!any)body.Children.Add(MainWindow.LText("暂无在线设备，请打开对方 LanLink。",14,"#65748B"));var tip=MainWindow.LText("文件会进入对方暂存区。可在“暂存文件”的发送任务中查看进度、取消或重试。",12,"#65748B");tip.TextWrapping=TextWrapping.Wrap;tip.Margin=new Thickness(0,14,0,16);body.Children.Add(tip);body.Children.Add(MainWindow.LButton("关闭",Close));WindowShell.Wrap(this,new Border{Background=MainWindow.Brush("#F7F8FB"),Child=new ScrollViewer{Content=body,VerticalScrollBarVisibility=ScrollBarVisibility.Auto}},true,true);
    }
  }
  public static class FileShareShell {
    static string Quote(string value){
      // Windows consumes one backslash per pair before the closing quote.
      int trailing=value.Length-value.TrimEnd('\\').Length;
      return "\""+value+new string('\\',trailing)+"\"";
    }
    public static void Register(){string exe=Process.GetCurrentProcess().MainModule.FileName;foreach(string kind in new[]{"*","Directory"})using(var key=Registry.CurrentUser.CreateSubKey("Software\\Classes\\"+kind+"\\shell\\LanLink.Share")){key.SetValue("",Locale.T("分享文件 · LanLink"));key.SetValue("Icon",exe);key.SetValue("MultiSelectModel","Single");using(var command=key.CreateSubKey("command"))command.SetValue("",Quote(exe)+" --data "+Quote(MainWindow.DataDir)+" --root "+Quote(MainWindow.Root)+" --share \"%1\"");}}
    public static void Enqueue(string[] files){if(files.Length==0||files.Length>100||files.Any(f=>!Path.IsPathRooted(f)))throw new IOException(Locale.T("文件路径无效"));string folder=Path.Combine(MainWindow.DataDir,"share-inbox");Directory.CreateDirectory(folder);string dest=Path.Combine(folder,Guid.NewGuid()+".json"),part=dest+".part";File.WriteAllText(part,new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(files));File.Move(part,dest);}
    public static IEnumerable<string[]> Drain(){string folder=Path.Combine(MainWindow.DataDir,"share-inbox");if(!Directory.Exists(folder))yield break;foreach(string file in Directory.GetFiles(folder,"*.json").Take(100)){string[] paths=null;try{paths=new System.Web.Script.Serialization.JavaScriptSerializer().Deserialize<string[]>(File.ReadAllText(file));if(paths.Length==0||paths.Length>100||paths.Any(p=>!Path.IsPathRooted(p)))paths=null;}catch{}try{File.Delete(file);}catch{}if(paths!=null)yield return paths;}}
  }
}
