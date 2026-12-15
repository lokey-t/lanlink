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
      row.Children.Add(group);return row;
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
    readonly StackPanel list=new StackPanel();
    readonly ComboBox filter;
    readonly TextBlock status=MainWindow.Text("",12,"#C04A5C"),empty=MainWindow.LText("暂存区是空的。收到文件后可选择“保存到…”或拖到文件夹。",14,"#65748B");
    readonly Dictionary<string,StageCard> cards=new Dictionary<string,StageCard>();
    bool loading,preview;
    public int RowCount {get{return cards.Values.Count(c=>!c.Sending);}}
    public void SetPreview(object data){preview=true;Display(data);}
    sealed class StageCard {
      public Grid View; public ProgressBar Bar; public TextBlock Name,Progress,Info,Error,Meta;
      public Border Icon; public WrapPanel Actions;public object Data;public string State,Peer,LocalError="";
      public bool Busy,Sending,Requested; public double Created;
    }
    public StagingPage(MainWindow owner){
      main=owner;filter=ChatRow.Filter(owner);
      RowDefinitions.Add(new RowDefinition{Height=GridLength.Auto});RowDefinitions.Add(new RowDefinition());
      RowDefinitions.Add(new RowDefinition{Height=GridLength.Auto});
      var top=new DockPanel{Margin=new Thickness(0,0,0,14)};
      var refresh=MainWindow.LButton("刷新",()=>main.Run(Refresh));DockPanel.SetDock(refresh,Dock.Right);top.Children.Add(refresh);
      DockPanel.SetDock(filter,Dock.Right);top.Children.Add(filter);filter.SelectionChanged+=delegate{FilterRows();};
      var title=new StackPanel();title.Children.Add(MainWindow.LText("暂存文件",26));status.Visibility=Visibility.Collapsed;
      status.TextWrapping=TextWrapping.Wrap;title.Children.Add(status);top.Children.Add(title);Children.Add(top);
      var body=new StackPanel();body.Children.Add(list);empty.TextWrapping=TextWrapping.Wrap;body.Children.Add(empty);
      var scroll=new ScrollViewer{Content=body,VerticalScrollBarVisibility=ScrollBarVisibility.Auto};SetRow(scroll,1);Children.Add(scroll);
      var send=MainWindow.LButton("发送文件",delegate{
        var picker=new OpenFileDialog{Multiselect=true};
        if(picker.ShowDialog(main)==true)main.ShareFromStaging(picker.FileNames);
      });
      send.Style=(Style)main.FindResource("Primary");
      var footer=new DockPanel();DockPanel.SetDock(send,Dock.Right);footer.Children.Add(send);
      footer.Children.Add((UIElement)WindowShell.Label("拖入文件或文件夹","upload"));
      var drop=new Border{CornerRadius=new CornerRadius(16),Padding=new Thickness(16,8,10,8),Margin=new Thickness(0,10,0,0),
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
    void FilterRows(){
      foreach(var c in cards.Values)c.View.Visibility=filter.SelectedIndex<=0||c.Peer==(string)filter.SelectedItem?Visibility.Visible:Visibility.Collapsed;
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
        list.Children.Remove(cards[key].View);cards.Remove(key);
      }
      int i=0;
      foreach(var card in cards.Values.OrderByDescending(c=>c.Created)){
        if(list.Children.Count<=i||list.Children[i]!=card.View){
          list.Children.Remove(card.View);list.Children.Insert(i,card.View);
        }
        i++;
      }
      ChatRow.Populate(filter,cards.Values.Select(c=>c.Peer));FilterRows();
      empty.Visibility=cards.Count==0?Visibility.Visible:Visibility.Collapsed;
    }
    StageCard MakeCard(object row,bool sending){
      var c=new StageCard{Sending=sending,Name=MainWindow.Text(Json.Text(row,"name"),15),Progress=MainWindow.Text("",12,"#5B6BD5"),
        Info=MainWindow.Text("",12,"#65748B"),Meta=MainWindow.Text("",12,"#65748B"),Error=MainWindow.Text("",12,"#C04A5C"),Actions=new WrapPanel()};
      c.Name.TextWrapping=TextWrapping.Wrap;c.Name.FontWeight=FontWeights.SemiBold;
      var stack=new StackPanel{MinWidth=300};var head=new DockPanel();
      string ext=System.IO.Path.GetExtension(c.Name.Text).TrimStart('.').ToUpperInvariant();
      bool folder=Json.Text(row,"type")=="folder";
      var badge=MainWindow.Text(ext,12,ext=="PDF"?"#C04A5C":ext=="ZIP"?"#9A6E1F":"#5B6BD5");
      badge.FontWeight=FontWeights.Bold;badge.HorizontalAlignment=HorizontalAlignment.Center;
      c.Icon=new Border{Width=46,Height=46,CornerRadius=new CornerRadius(10),Background=MainWindow.Brush(ext=="PDF"?"#FBE9EC":ext=="ZIP"?"#FBF1DE":sending?"#FFFFFF":"#ECEEFC"),
        Margin=new Thickness(0,0,12,0),ClipToBounds=true,Child=folder||ext.Length==0||ext.Length>5?WindowShell.Glyph(folder?"files":"file",24):badge};
      head.Children.Add(c.Icon);
      var labels=new StackPanel{VerticalAlignment=VerticalAlignment.Center};
      labels.Children.Add(c.Name);c.Progress.Margin=new Thickness(0,4,0,0);labels.Children.Add(c.Progress);
      head.Children.Add(labels);stack.Children.Add(head);
      c.Bar=new ProgressBar{BorderThickness=new Thickness(0),Height=7,Maximum=1,Margin=new Thickness(0,10,0,0),Foreground=MainWindow.Brush("#5B6BD5"),Background=MainWindow.Brush("#DFE5EF")};
      stack.Children.Add(c.Bar);c.Info.TextWrapping=TextWrapping.Wrap;c.Info.Margin=new Thickness(0,6,0,0);stack.Children.Add(c.Info);
      c.Error.TextWrapping=TextWrapping.Wrap;stack.Children.Add(c.Error);stack.Children.Add(c.Actions);
      c.View=ChatRow.Wrap(stack,c.Meta,sending,!sending&&main.IsPhone(Json.Text(row,"source")));return c;
    }
    static readonly System.Threading.SemaphoreSlim imageSlots=new System.Threading.SemaphoreSlim(2);
    async Task Thumbnail(StageCard card,string id){
      await imageSlots.WaitAsync();
      try{
        var response=await main.Client.Call("stage-thumbnail",new{id=id,sending=card.Sending});
        var file=Json.Text(response,"path");if(String.IsNullOrEmpty(file))return;
        var bitmap=await Task.Run(delegate{
          using(var stream=File.OpenRead(file)){
            if(stream.Length>32*1024*1024)return null;
            var probe=System.Windows.Media.Imaging.BitmapFrame.Create(stream,System.Windows.Media.Imaging.BitmapCreateOptions.DelayCreation,System.Windows.Media.Imaging.BitmapCacheOption.None);
            if((long)probe.PixelWidth*probe.PixelHeight>64000000||probe.PixelHeight>probe.PixelWidth*12L)return null;
            stream.Position=0;
            var img=new System.Windows.Media.Imaging.BitmapImage();img.BeginInit();
            img.CacheOption=System.Windows.Media.Imaging.BitmapCacheOption.OnLoad;img.StreamSource=stream;
            img.DecodePixelWidth=120;img.EndInit();img.Freeze();return img;
          }
        });
        if(bitmap!=null)card.Icon.Child=new Image{Source=bitmap,Stretch=Stretch.UniformToFill};
      }catch(Exception){ /* The typed badge remains if the original is no longer available. */ }
      finally{imageSlots.Release();}
    }
    void UpdateCard(StageCard c,object row,string id){
      c.Data=row;c.Created=Json.Number(row,"created",0);c.Peer=Json.Text(row,c.Sending?"targetName":"sourceName");
      c.Meta.Text=(c.Sending?Locale.T("本机")+" → ":"")+c.Peer+"   "+ChatRow.Time(c.Created);
      string state=Json.Text(row,"state");bool active=state=="sending"||state=="receiving";
      double size=Json.Number(row,"size",0),done=Json.Number(row,"received",0),rate=Json.Number(row,"bytesPerSecond",0);
      c.Bar.Visibility=c.Info.Visibility=active?Visibility.Visible:Visibility.Collapsed;
      c.Bar.IsIndeterminate=active&&(size<=0||(c.Sending&&done==0));
      c.Bar.Value=Math.Min(1,Math.Max(0,done/Math.Max(1,size)));
      string label=Locale.T(UiText.TransferState(state,c.Sending,done,size));
      if(active&&!c.Bar.IsIndeterminate)label=Locale.T(c.Sending?"发送中 · ":"传输中 · ")+(100*c.Bar.Value).ToString("0")+"%";
      c.Progress.Text=(active?"":Size(size)+"   ·   ")+label;
      c.Progress.Foreground=MainWindow.Brush(state=="ready"||state=="completed"?"#2F8566":state=="failed"?"#C04A5C":"#5B6BD5");
      c.Info.Text=c.Bar.IsIndeterminate?Size(size):Size(done)+" / "+Size(size);
      if(rate>0&&done<size)c.Info.Text+="    "+Size(rate)+"/s  ·  "+Locale.Format("剩余 {0} 秒",Math.Ceiling((size-done)/rate).ToString());
      if(!preview&&!c.Requested&&(state=="ready"||c.Sending)&&System.Text.RegularExpressions.Regex.IsMatch(c.Name.Text,@"\.(png|jpe?g|webp)$",System.Text.RegularExpressions.RegexOptions.IgnoreCase)){
        c.Requested=true;main.Run(()=>Thumbnail(c,id));
      }
      if(!c.Busy){
        if(c.State!=state){c.State=state;c.LocalError="";BuildActions(c,id,c.Sending);}
        c.Error.Text=c.LocalError!=""?c.LocalError:MainWindow.DisplayErrorOrEmpty(Json.Text(row,"error"));
        c.Error.Visibility=c.Error.Text==""?Visibility.Collapsed:Visibility.Visible;
      }
    }
    Button ActionButton(StageCard card,string title,Func<Task> action){var button=MainWindow.LButton(title,()=>main.Run(()=>Perform(card,action)));ChatRow.Compact(button);card.Actions.Children.Add(button);return button;}
    async Task Perform(StageCard card,Func<Task> action){if(card.Busy)return;card.Busy=true;card.Actions.IsEnabled=false;card.LocalError="";card.Error.Text="";try{await action();}catch(Exception ex){card.LocalError=MainWindow.DisplayError(ex.Message);card.Error.Text=card.LocalError;card.Error.Visibility=Visibility.Visible;}finally{card.Busy=false;card.Actions.IsEnabled=true;}await Refresh();}
    void BuildActions(StageCard card,string id,bool sending){
      card.Actions.Children.Clear();string state=card.State;
      if(sending){
        if(state=="failed"||state=="cancelled"||state=="canceled")ActionButton(card,"重新发送",async()=>{var result=await main.Client.Call("stage-outgoing-retry",new{id=id});main.NotifyTransient(Json.Text(result,"message"));});
        if(state!="ready" && state!="complete" && state!="completed" && state!="cancelled" && state!="canceled")ActionButton(card,"取消发送",async()=>{await main.Client.Call("stage-outgoing-cancel",new{id=id});main.NotifyTransient(Locale.T("已取消发送，其他任务继续。"));});
        if(state=="failed" || state=="cancelled" || state=="canceled" || state=="completed" || state=="complete" || state=="ready")ActionButton(card,"清除记录",async()=>{if(!main.Confirm(main,Locale.T("清除发送记录"),Locale.T("清除“")+Json.Text(card.Data,"name")+Locale.T("”的发送记录？尚未完成的分享将结束。原文件和对方已保存的文件不受影响。")))return;await main.Client.Call("stage-outgoing-remove",new{id=id});main.NotifyTransient(Locale.T("发送记录已清除，可重新选择文件分享。"));});
        return;
      }
      if(state=="ready"){
        ActionButton(card,"保存到…",()=>SaveTo(card,id));
        ActionButton(card,"在文件夹中显示",async()=>{var ready=await main.Client.Call("stage-ready",new{id=id});System.Diagnostics.Process.Start(new ProcessStartInfo("explorer.exe","/select,\""+Json.Text(ready,"path")+"\""){UseShellExecute=true});});
        var drag=MainWindow.LText("拖到文件夹",12,"#5B6BD5");drag.Margin=new Thickness(0,0,14,0);drag.Cursor=Cursors.Hand;Point down=new Point();bool pressed=false;drag.MouseLeftButtonDown+=(s,e)=>{down=e.GetPosition(drag);pressed=true;};drag.MouseLeftButtonUp+=(s,e)=>pressed=false;
        drag.MouseMove+=async(s,e)=>{if(!pressed||card.Busy||e.LeftButton!=MouseButtonState.Pressed||(e.GetPosition(drag)-down).Length<6)return;pressed=false;await Perform(card,async()=>{var ready=await main.Client.Call("stage-ready",new{id=id});var payload=new DataObject(DataFormats.FileDrop,new[]{Json.Text(ready,"path")});var effect=DragDrop.DoDragDrop(drag,payload,DragDropEffects.Copy);if(effect==DragDropEffects.Copy)main.NotifyTransient(Locale.T("复制已交给文件管理器。请确认目标文件已保存，再删除暂存副本。"));});};card.Actions.Children.Add(drag);
      }else if(state=="receiving"||state=="queued")ActionButton(card,"取消传输",async()=>{await main.Client.Call("stage-cancel",new{id=id});main.NotifyTransient(Locale.T("已取消传输，可稍后重试；其他任务继续。"));});
      else ActionButton(card,state=="pending"?"开始传输":"重新传输",async()=>{var result=await main.Client.Call("stage-start",new{id=id});main.NotifyTransient(Json.Text(result,"message"));});
      if(state!="receiving" && state!="queued")ActionButton(card,"删除",async()=>{if(!main.Confirm(main,Locale.T("删除暂存副本"),Locale.T("删除“")+Json.Text(card.Data,"name")+Locale.T("”的暂存副本？尚未保存的文件将无法从本机恢复。")))return;await main.Client.Call("stage-remove",new{id=id});main.NotifyTransient(Locale.T("已删除暂存副本。"));});
    }
    sealed class FolderOwner : System.Windows.Forms.IWin32Window { public IntPtr Handle { get; private set; } public FolderOwner(Window window){Handle=new System.Windows.Interop.WindowInteropHelper(window).Handle;} }
    async Task SaveTo(StageCard card,string id){
      string destination;
      if(Json.Text(card.Data,"type")=="folder"){
        using(var picker=new System.Windows.Forms.FolderBrowserDialog{Description=Locale.T("选择保存文件夹的位置；已有同名文件夹时将保留暂存副本。"),ShowNewFolderButton=true}){if(picker.ShowDialog(new FolderOwner(main))!=System.Windows.Forms.DialogResult.OK)return;destination=Path.Combine(picker.SelectedPath,Json.Text(card.Data,"name"));}
      }else{var picker=new SaveFileDialog{Title=Locale.T("保存暂存文件（不覆盖已有文件）"),FileName=Json.Text(card.Data,"name"),OverwritePrompt=false,CheckPathExists=true,AddExtension=false};if(picker.ShowDialog(main)!=true)return;destination=picker.FileName;}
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
