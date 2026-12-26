using System;
using System.Collections.Generic;
using System.IO.MemoryMappedFiles;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Interop;
using System.Runtime.InteropServices;

namespace LanLink.Desktop {
  public sealed class RemoteWindow : Window {
    static Brush VideoBrush(string color) { return (Brush)new BrushConverter().ConvertFromString(color); }
    static TextBlock VideoText(string text, double size=14, string color="#D7DCE5") {
      var block=MainWindow.Text(text,size);block.Foreground=VideoBrush(color);return block;
    }

    readonly MainWindow main; readonly Device device;
    readonly Image image = new Image { Stretch = Stretch.Uniform, Focusable = true };
    readonly TextBlock status = VideoText(Locale.T("正在获取屏幕…"), 12);
    Border statusBanner; Button retryControlButton; int statusVersion;
    Border lockOverlay;
    Button wakePhone;
    TextBlock lockTitle, wakeError;
    bool displayPollPending, displayActionPending;
    double phoneWakeGraceUntil;
    int displayRevision;
    readonly System.Windows.Threading.DispatcherTimer displayTimer = new System.Windows.Threading.DispatcherTimer {
      Interval = TimeSpan.FromMilliseconds(750)
    };
    readonly TextBlock modeStat=VideoText(Locale.T("仅查看"),11,"#D7DCE5"),codecStat=VideoText("--",11,"#A9B2C2"),fpsStat=VideoText("-- fps",11,"#A9B2C2"),bitrateStat=VideoText("-- Mbps",11,"#A9B2C2");
    readonly System.Diagnostics.Stopwatch frameClock=System.Diagnostics.Stopwatch.StartNew();
    readonly Queue<double> displayedFrames=new Queue<double>();bool picturePending;
    readonly System.Windows.Threading.DispatcherTimer fpsTimer=new System.Windows.Threading.DispatcherTimer{Interval=TimeSpan.FromMilliseconds(250)};
    void PicturePresented(object sender,EventArgs args){if(picturePending&&IsVisible&&WindowState!=WindowState.Minimized){picturePending=false;displayedFrames.Enqueue(frameClock.Elapsed.TotalMilliseconds);}}
    void UpdateFPS(){double now=frameClock.Elapsed.TotalMilliseconds;while(displayedFrames.Count>0&&displayedFrames.Peek()<=now-1000)displayedFrames.Dequeue();fpsStat.Text=displayedFrames.Count+" fps";}
    bool restoredGeometry, loadingGeometry=true;
    Grid sidebar;Button navigationExpand;Border sidebarClip;FrameworkElement remoteCaption;
    double sidebarExtent, sidebarFrom;readonly System.Diagnostics.Stopwatch sidebarClock=new System.Diagnostics.Stopwatch();
    Action sidebarAnimationProbe;
    readonly System.Windows.Threading.DispatcherTimer sidebarTimer=new System.Windows.Threading.DispatcherTimer(System.Windows.Threading.DispatcherPriority.Render){Interval=TimeSpan.FromMilliseconds(16)};
    public bool SidebarCollapsed {get;private set;}
    void ApplySidebarExtent(double extent){sidebarExtent=extent;sidebarClip.Width=extent;}
    bool previewPicture, moving, keepBright;
    readonly Dictionary<string,Button> phoneTools=new Dictionary<string,Button>();
    readonly TextBlock toastText=VideoText("",13,"#FFFFFF");
    readonly System.Windows.Threading.DispatcherTimer toastTimer=new System.Windows.Threading.DispatcherTimer{Interval=TimeSpan.FromSeconds(3)};
    Border toast;
    void ShowToast(string message){
      toastText.Text=message;
      toast.Visibility=Visibility.Visible;
      toastTimer.Stop();toastTimer.Start();
    }
    const double MacInset=10;
    bool MacTarget {get{return device.Platform=="darwin";}}
    bool FixedAspect {get{return MacTarget||device.Platform=="android";}}
    double FrameInsets {get{return MacTarget?2*MacInset:2;}}
    internal double BarHeight {get{return MacTarget?38:86;}}
    internal double SideWidth {get;private set;}
    Grid viewer;
    void SetSideWidth(double width){
      if(width==SideWidth)return;
      double delta=width-SideWidth;
      SideWidth=width;
      viewer.Margin=new Thickness(0,0,width,0);
      MinWidth+=delta;
      Width+=delta;
      if(beforeZoom.HasValue){
        var original=beforeZoom.Value;original.Width+=delta;beforeZoom=original;
      }
      ClampWindow();
      PositionDock();
    }
    Grid sideDock;
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hwnd,out SizingRect rect);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr hwnd,IntPtr after,int x,int y,int w,int h,uint flags);

    // Keep a single HWND. The bars slide behind the rounded picture frame
    // into reserved transparent space, without resizing the video surface.
    sealed class EdgeBar {
      public bool Visible {get{return Crop.Visibility==Visibility.Visible;}}
      public readonly Grid Crop;
      readonly TranslateTransform slide=new TranslateTransform();
      readonly FrameworkElement content;
      readonly bool above;
      readonly double height;
      readonly System.Windows.Threading.DispatcherTimer hide=new System.Windows.Threading.DispatcherTimer{Interval=TimeSpan.FromSeconds(5)};
      int revision;
      public bool Showing {get;private set;}
      public EdgeBar(RemoteWindow owner,FrameworkElement view,bool top){
        above=top;height=top?38:48;content=view;
        content.Height=height;content.IsHitTestVisible=false;
        slide.Y=top?height:-height;
        var panel=new Border{Background=Brushes.Black,CornerRadius=top?new CornerRadius(20,20,0,0):new CornerRadius(0,0,20,20),
          RenderTransform=slide,Child=view,Padding=top?new Thickness(6,0,6,20):new Thickness(6,20,6,0)};
        Crop=new Grid{Height=height+20,ClipToBounds=true,Visibility=Visibility.Collapsed,
          VerticalAlignment=top?VerticalAlignment.Top:VerticalAlignment.Bottom};
        panel.SizeChanged+=delegate{
          panel.Clip=new RectangleGeometry(new Rect(0,top?0:-20,panel.ActualWidth,height+40),20,20);
        };
        Crop.Children.Add(panel);
        owner.viewer.Children.Insert(0,Crop);
        Crop.MouseEnter+=delegate{if(!owner.previewPicture)Touch();};
        Crop.MouseMove+=delegate{if(!owner.previewPicture)Touch();};
        Crop.PreviewMouseDown+=delegate{owner.Used();Touch();};
        hide.Tick+=delegate{
          if(owner.moving||owner.dragging||(Crop.IsMouseOver&&!owner.previewPicture)){Touch();return;}
          Set(false);
        };
      }
      public void Touch(){hide.Stop();if(Showing)hide.Start();}
      public void Set(bool open,bool immediate=false){
        if(open==Showing&&!immediate)return;
        int token=++revision;Showing=open;content.IsHitTestVisible=open;
        if(open){Crop.Visibility=Visibility.Visible;Touch();}else hide.Stop();
        double to=open?0:above?height:-height;
        var ease=new CubicEase{EasingMode=EasingMode.EaseInOut};
        double from=slide.Y;
        slide.BeginAnimation(TranslateTransform.YProperty,null);slide.Y=to;
        if(immediate||!SystemParameters.ClientAreaAnimation||Math.Abs(from-to)<.1){Crop.Visibility=open?Visibility.Visible:Visibility.Collapsed;return;}
        var motion=new DoubleAnimation(from,to,TimeSpan.FromMilliseconds(185)){EasingFunction=ease,FillBehavior=FillBehavior.Stop};
        motion.Completed+=delegate{if(token==revision&&!Showing)Crop.Visibility=Visibility.Collapsed;};
        slide.BeginAnimation(TranslateTransform.YProperty,motion);
      }
    }
    EdgeBar titleBar,keyBar;
    void AnimateEdges(bool title,bool keys){
      titleBar.Set(title);
      if(keyBar!=null)keyBar.Set(keys);
    }
    void ResetEdges(){
      if(titleBar!=null)titleBar.Set(false,true);
      if(keyBar!=null)keyBar.Set(false,true);
    }
    void Edges(Point point){
      if(moving||dragging||point.X<0||point.X>ActualWidth-SideWidth)return;
      bool top=point.Y>=0&&point.Y<=(titleBar.Showing?32:22);
      bool bottom=keyBar!=null&&point.Y<=ActualHeight-BarHeight&&point.Y>=ActualHeight-BarHeight-(keyBar.Showing?32:22);
      if(!top&&!bottom)return;
      AnimateEdges(top||titleBar.Showing,bottom||(keyBar!=null&&keyBar.Showing));
      if(top)titleBar.Touch();
      if(bottom)keyBar.Touch();
    }
    void PhoneTool(StackPanel panel,string operation,string title){
      var svg=new System.Xml.XmlDocument{XmlResolver=null};
      svg.Load(System.IO.Path.Combine(MainWindow.Root,"src/assets/remote-"+operation+".svg"));
      var icon=new System.Windows.Shapes.Path{Width=24,Height=24,Data=Geometry.Parse(((System.Xml.XmlElement)svg.GetElementsByTagName("path")[0]).GetAttribute("d")),
        Stroke=Brushes.White,StrokeThickness=1.8,StrokeStartLineCap=PenLineCap.Round,StrokeEndLineCap=PenLineCap.Round,StrokeLineJoin=PenLineJoin.Round};
      var button=MainWindow.Button("",()=>Run(async()=>{
        if(displayActionPending)return;
        displayActionPending=true;displayRevision++;
        try{
          if(!controlling)throw new Exception(Locale.T("请先开始控制"));
          var state=operation=="keep-bright"
            ?await main.Client.Call("remote-display",new{id=device.Id,operation=operation,enabled=!keepBright})
            :await main.Client.Call("remote-display",new{id=device.Id,operation=operation});
          if(!closed&&operation!="shake")ApplyPhoneDisplay(state);
        }catch(Exception error){
          if(!closed)ShowToast(MainWindow.DisplayError(error.Message));
        }finally{
          displayActionPending=false;
          if(!closed)image.Focus();
        }
      }));
      phoneTools.Add(operation,button);
      button.Visibility=Visibility.Collapsed;
      var indicator=new Border{Width=7,Height=7,CornerRadius=new CornerRadius(4),Background=MainWindow.Brush("#5B6BD5"),
        HorizontalAlignment=HorizontalAlignment.Right,VerticalAlignment=VerticalAlignment.Top,Visibility=Visibility.Hidden};
      var face=new Grid{Width=36,Height=32};face.Children.Add(icon);face.Children.Add(indicator);
      button.Tag=indicator;button.Content=face;button.Width=44;button.Height=40;button.Padding=new Thickness(0);button.BorderThickness=new Thickness(0);
      button.Background=Brushes.Transparent;
      button.MouseEnter+=delegate{indicator.Background=MainWindow.Brush("#5B6BD5");icon.Stroke=((SolidColorBrush)MainWindow.Brush("#ECEEFC")).Color.R>128?Brushes.Black:Brushes.White;};
      button.MouseLeave+=delegate{indicator.Background=Brushes.White;icon.Stroke=Brushes.White;};
      ToolTipService.SetInitialShowDelay(button,550);
      UiLocale.Bind(button,FrameworkElement.ToolTipProperty,title);
      UiLocale.Bind(button,System.Windows.Automation.AutomationProperties.NameProperty,title);
      panel.Children.Add(button);
    }
    void FinishSidebarAnimation(){if(!sidebarTimer.IsEnabled)return;sidebarTimer.Stop();ApplySidebarExtent(SidebarCollapsed?0:64);}
    void ToggleSidebar() {
      if(sidebar==null)return;
      if(SidebarCollapsed&&phoneTools.Count>0&&!phoneTools.Values.Any(b=>b.Visibility==Visibility.Visible)){
        ShowToast(Locale.T(controlling?"手机工具暂不可用，请检查手机端版本和输入助手":"请先开始控制"));
        Run(RefreshPhoneDisplay);
        return;
      }
      SidebarCollapsed=!SidebarCollapsed;
      if(!SidebarCollapsed)SetSideWidth(64);
      sidebar.IsHitTestVisible=!SidebarCollapsed;sidebar.IsEnabled=!SidebarCollapsed;
      sidebarTimer.Stop();sidebarFrom=sidebarExtent;
      if(loadingGeometry)ApplySidebarExtent(SidebarCollapsed?0:64);else{sidebarClock.Restart();sidebarTimer.Start();}
      navigationExpand.ToolTip=SidebarCollapsed?Locale.T("展开侧栏"):Locale.T("收起侧栏");
      System.Windows.Automation.AutomationProperties.SetName(navigationExpand,(string)navigationExpand.ToolTip);
      navigationExpand.Content=WindowShell.Glyph(SidebarCollapsed?"expand-right":"collapse-left",18);((System.Windows.Shapes.Path)((Viewbox)navigationExpand.Content).Child).Stroke=VideoBrush("#C7CDD8");
    }
    readonly TaskCompletionSource<object> closeCompletion = new TaskCompletionSource<object>();
    Task frameTask = Task.FromResult(0), releaseTask = Task.FromResult(0); TaskCompletionSource<object> prepareCompletion;
    public Task Completion { get { return closeCompletion.Task; } }
    bool closed, controlling, moveBusy, wantsControl = true, fitted, fallbackAccepted, showingModeDialog, conflict; int sessionVersion; object pendingMove; Task inputs = Task.FromResult(0); DateTime retryAt;
    readonly double openedAt = (DateTime.UtcNow-new DateTime(1970,1,1)).TotalMilliseconds;
    public bool ControlRequested { get; private set; }
    public int NavigationKeyCount { get; private set; }
    public bool HasRightToolbar { get; private set; }
    public string DeviceId { get { return device.Id; } }
    bool resumeOnActivate;
    readonly HashSet<int> heldButtons=new HashSet<int>();
    Task pressReady=Task.FromResult(0);
    async Task Press(object position,int button,Task previous){
      await previous;
      await ActivateForClick();
      if(!controlling||!IsActive||closed){image.ReleaseMouseCapture();return;}
      heldButtons.Add(button);await SendButton(position,button,true);
    }
    async Task ActivateForClick(){
      if(controlling||closed||conflict||!prepared||(!resumeOnActivate&&!wantsControl))return;
      await ResumeAfterFocus();
      if(!controlling&&!preparing)await BeginControl();
      if(preparing&&prepareCompletion!=null)await Task.WhenAny(prepareCompletion.Task,Task.Delay(900));
    }
    readonly HashSet<string> forwardedKeys = new HashSet<string>();
    string inputFailure;
    Border navigationHotspot, screenFrame; StackPanel navigationKeys;
    bool preparing, prepared, freshRequest=true; double screenRatio = .5; DateTime acquiredAt;
    bool restarting;
    int streamRevision;
    [StructLayout(LayoutKind.Sequential)] struct SizingRect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, int message, IntPtr wParam, IntPtr lParam);
    internal void HidePreviewOverlays(){ResetEdges();}
    internal void PreviewEdge(int edge){AnimateEdges(edge<0,edge>0);}
    internal void ShowNavigationPreview() { AnimateEdges(true,true); }
    internal void VerifyExternalBars(){
      UpdateLayout();
      if(!titleBar.Visible||!keyBar.Visible)throw new Exception("External bars missing");
      var top=titleBar.Crop.PointToScreen(new Point(0,38));
      var bottom=keyBar.Crop.PointToScreen(new Point(0,20));
      if(top.Y>screenFrame.PointToScreen(new Point()).Y+1||bottom.Y<screenFrame.PointToScreen(new Point(0,screenFrame.ActualHeight)).Y-1)
        throw new Exception("Remote bars cover picture");
      if(Math.Abs(navigationKeys.TranslatePoint(new Point(navigationKeys.ActualWidth/2,0),navigationHotspot).X-navigationHotspot.ActualWidth/2)>1)
        throw new Exception("Navigation not centered");
    }
    internal async Task VerifyDockAndTimeout(){
      WindowState=WindowState.Minimized;
      await System.Windows.Threading.Dispatcher.Yield(System.Windows.Threading.DispatcherPriority.Background);
      if(WindowState!=WindowState.Minimized||titleBar.Visible||keyBar.Visible)throw new Exception("Minimizing must retract both bars");
      WindowState=WindowState.Normal;
      await Dispatcher.InvokeAsync(UpdateLayout,System.Windows.Threading.DispatcherPriority.Render);
      Edges(new Point(90,12));
      Edges(new Point(90,ActualHeight-BarHeight-12));
      VerifyExternalBars();
      var area=CurrentWorkArea();
      double x=Left,y=Top;
      Left=area.Left;Top=area.Top;
      await Task.Delay(120);
      var source=PresentationSource.FromVisual(this);
      foreach(var tool in new[]{titleBar.Crop,keyBar.Crop,sideDock})
        if(PresentationSource.FromVisual(tool)!=source)throw new Exception("Detached remote toolbar");
      VerifyExternalBars();
      Left=x;Top=y;
      titleBar.Touch();keyBar.Touch();
      await Task.Delay(2000);
      Edges(new Point(90,ActualHeight-BarHeight-2));
      await Task.Delay(3800);
      if(titleBar.Visible||!keyBar.Showing)throw new Exception("Independent five second timers failed: title="+titleBar.Showing+" open="+titleBar.Visible+" keys="+keyBar.Showing);
      await Task.Delay(1900);
      if(keyBar.Visible||SideWidth==0)throw new Exception("Navigation timeout changed the sidebar");
    }
    internal void ShowMetricsPreview(){
      string path=Environment.GetEnvironmentVariable("LANLINK_PREVIEW_PHONE");
      if(!string.IsNullOrEmpty(path)){
        previewPicture=true;var sample=new BitmapImage(new Uri(path));image.Source=sample;FitScreen(sample.PixelWidth,sample.PixelHeight);
        statusBanner.Visibility=Visibility.Collapsed;
      }
      modeStat.Text=Locale.T("正在控制");codecStat.Text="H.264";fpsStat.Text="60 fps";bitrateStat.Text="8.0 Mbps";}
    internal void VerifyFooter(){
      UpdateLayout();
      if(navigationKeys.Children.Count!=3||titleBar.Crop.VerticalAlignment!=VerticalAlignment.Top||keyBar.Crop.VerticalAlignment!=VerticalAlignment.Bottom)
        throw new Exception("Remote bar layout invalid");
    }
    double[] LayoutSnapshot(){UpdateLayout();var picture=screenFrame.PointToScreen(new Point());return new[]{Left,Top,Width-SideWidth,Height,picture.X,picture.Y,screenFrame.ActualWidth,screenFrame.ActualHeight};}
    void VerifyStableLayout(double[] before){var after=LayoutSnapshot();for(int i=0;i<before.Length;i++)if(Math.Abs(before[i]-after[i])>1)throw new Exception("Sidebar moved the window, picture or navigation: "+i+" before="+before[i]+" after="+after[i]);VerifyFooter();if(sidebarClip.ActualWidth>64)throw new Exception("Tools must fit the edge overlay");}
    internal void CollapseForTest(){var before=LayoutSnapshot();if(!SidebarCollapsed)ToggleSidebar();if(sidebar.IsHitTestVisible || navigationExpand.Visibility!=Visibility.Visible)throw new Exception("Hidden sidebar must not receive input");VerifyStableLayout(before);}
    internal void ExpandForTest(){var before=LayoutSnapshot();navigationExpand.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));if(SidebarCollapsed || !sidebar.IsHitTestVisible)throw new Exception("Expanded sidebar must receive input");VerifyStableLayout(before);}
    internal async Task WaitSidebarForTest(){for(int i=0;i<150 && sidebarTimer.IsEnabled;i++)await Task.Delay(20);if(sidebarTimer.IsEnabled)throw new Exception("Sidebar animation timed out");UpdateLayout();}
    internal async Task VerifySidebarAnimation(){var before=LayoutSnapshot();if(SidebarCollapsed)ExpandForTest();await WaitSidebarForTest();var middle=new TaskCompletionSource<bool>();sidebarAnimationProbe=delegate{if(sidebarExtent>0 && sidebarExtent<64){try{VerifyStableLayout(before);middle.TrySetResult(true);}catch(Exception ex){middle.TrySetException(ex);}}};CollapseForTest();if(await Task.WhenAny(middle.Task,Task.Delay(3000))!=middle.Task)throw new Exception("Sidebar must expose intermediate widths");await middle.Task;sidebarAnimationProbe=null;await Task.Delay(1);ExpandForTest();await WaitSidebarForTest();if(Math.Abs(sidebarExtent-64)>.1)throw new Exception("Interrupted animation must reach expanded position");VerifyStableLayout(before);CollapseForTest();await WaitSidebarForTest();if(Math.Abs(sidebarExtent)>.1)throw new Exception("Sidebar must retract completely");VerifyStableLayout(before);}
    internal void VerifyResizeAspect() {
      var scale=PresentationSource.FromVisual(this).CompositionTarget.TransformToDevice;
      double extraW=(ActualWidth-image.ActualWidth)*scale.M11, extraH=(ActualHeight-image.ActualHeight)*scale.M22;
      IntPtr memory=Marshal.AllocHGlobal(Marshal.SizeOf(typeof(SizingRect)));
      try { for(int edge=1;edge<=8;edge++) {
        Marshal.StructureToPtr(new SizingRect {Left=50,Top=50,Right=750,Bottom=1050},memory,false);
        SendMessage(new WindowInteropHelper(this).Handle,0x0214,new IntPtr(edge),memory);
        var r=(SizingRect)Marshal.PtrToStructure(memory,typeof(SizingRect));
        double ratio=(r.Right-r.Left-extraW)/(r.Bottom-r.Top-extraH);
        if(Math.Abs(ratio-screenRatio)>.003)throw new Exception(device.Platform+" resize edge="+edge+" ratio="+ratio+" expected="+screenRatio);
      } } finally {Marshal.FreeHGlobal(memory);}
    }
    internal void VerifyMacViewport() {
      previewPicture=true;
      var pixels=Enumerable.Repeat(0x354661,640*400).ToArray();
      image.Source=BitmapSource.Create(640,400,96,96,PixelFormats.Bgr32,null,pixels,640*4);
      UpdateStatusBanner();FitScreen(640,400);UpdateLayout();
      VerifyResizeAspect();
      Edges(new Point(90,ActualHeight-BarHeight-1));
      if(BarHeight!=38||keyBar!=null||navigationExpand!=null||HasRightToolbar||sideDock!=null||SideWidth!=0)
        throw new Exception("Unexpected bottom or side tools in Mac viewer");
      Edges(new Point(90,1));if(!titleBar.Showing)throw new Exception("Missing Mac title controls");
      ResetEdges();
      Height+=80;ClampWindow(); // A pre-existing window may have a different aspect.
      for(int state=0;state<3;state++){
        if(state>0)ToggleRemoteZoom();
        UpdateLayout();
        var origin=image.TranslatePoint(new Point(),viewer);
        double w=image.ActualWidth,h=image.ActualHeight;
        var edges=new[]{origin.X,origin.Y-38,viewer.ActualWidth-origin.X-w,viewer.ActualHeight-origin.Y-h};
        if(edges.Any(n=>Math.Abs(n-MacInset)>1)||Math.Abs(w-1.6*h)>2)
          throw new Exception("Incorrect Mac viewport "+w+"x"+h+" insets "+string.Join(",",edges));
        foreach(double x in new[]{0,.5,1})foreach(double y in new[]{0,.5,1}){
          var p=new Point(x*(w+4)-2,y*(h+4)-2);
          dynamic move=Coordinates(p);
          if(screenFrame.InputHitTest(image.TranslatePoint(p,screenFrame))==null||move==null||
             Math.Abs(move.x-x)>.00001||Math.Abs(move.y-y)>.00001)
            throw new Exception("Mac pointer mismatch at "+x+","+y);
        }
      }
    }
    internal void VerifyPhoneSizing() {
      UpdateLayout();
      // Exercise real picture layout: an empty viewer does not expose Image's desired size.
      var sample = BitmapSource.Create(720,1600,96,144,PixelFormats.Bgr32,null,new byte[720*1600*4],720*4);sample.Freeze();
      image.Source=sample; FitScreen(720,1600); UpdateLayout();
      if(Math.Abs(screenFrame.ActualWidth/screenFrame.ActualHeight-720.0/1600)>.001 || Math.Abs(image.ActualHeight-screenFrame.ActualHeight)>1 || Math.Abs(image.ActualWidth-screenFrame.ActualWidth)>1) throw new Exception("Phone frame must fill the picture without letterboxing: frame="+screenFrame.ActualWidth+"x"+screenFrame.ActualHeight+" image="+image.ActualWidth+"x"+image.ActualHeight);
      if(titleBar.Showing||keyBar.Showing)throw new Exception("Bars must start retracted");
      if(navigationKeys.Children.Count!=3||((Button)navigationKeys.Children[0]).Width<64)throw new Exception("Navigation keys missing");
      VerifyResizeAspect();
      Edges(new Point(90,1));if(!remoteCaption.IsHitTestVisible||navigationHotspot.IsHitTestVisible)throw new Exception("Title hover failed");
      Edges(new Point(90,ActualHeight-BarHeight-2));if(!remoteCaption.IsHitTestVisible||!navigationHotspot.IsHitTestVisible)throw new Exception("Navigation hover failed");
      Edges(new Point(90,ActualHeight/2));if(!remoteCaption.IsHitTestVisible||!navigationHotspot.IsHitTestVisible)throw new Exception("Bars must linger");
      var area=CurrentWorkArea();
      FitScreen(1080,2400);UpdateLayout();
      double portraitWidth=Width-SideWidth,portraitHeight=Height-BarHeight;
      Left=area.Right-Width;Top=area.Bottom-Height;FitScreen(2400,1080);UpdateLayout();
      if(portraitHeight<area.Width-90&&(Math.Abs(Width-SideWidth-portraitHeight)>2||Math.Abs(Height-BarHeight-portraitWidth)>2))
        throw new Exception("Rotation must swap dimensions "+portraitWidth+"x"+portraitHeight+" => "+Width+"x"+Height);
      if(Left<area.Left-1||Top<area.Top-1||Left+Width>area.Right+1||Top+Height>area.Bottom+1)throw new Exception("Landscape phone escaped its monitor");
      FitScreen(720,1600);UpdateLayout();
      ToggleRemoteZoom();UpdateLayout();
      double y=Top,h=Height;
      AnimateEdges(true,false);AnimateEdges(false,true);ResetEdges();
      if(Math.Abs(Top-y)>1||Math.Abs(Height-h)>1)throw new Exception("Zoomed picture moved on hover");
      ToggleRemoteZoom();UpdateLayout();
    }
    // Only an explicit drag arms docking. Timers never move the video HWND.
    readonly System.Windows.Threading.DispatcherTimer dockTimer=new System.Windows.Threading.DispatcherTimer{Interval=TimeSpan.FromMilliseconds(90)};
    readonly string dockId=Guid.NewGuid().ToString("N");
    string dockEdge;
    bool dragging,folded,wasNear;
    string blockedEdge;
    SizingRect dragStart;
    System.Drawing.Rectangle dragArea;
    System.Drawing.Point dragPointer, dragPosition;
    double armAt,lastUse,renewAt;
    Rect revealZone,markZone;

    Border dockLight;
    Popup dockMark;
    double Now {get{return frameClock.Elapsed.TotalSeconds;}}
    async void ReserveEdge(bool drag=false){
      renewAt=Now+2;
      try{
        object rect=null;
        if(!drag&&dockEdge!=null)rect=new{left=revealZone.Left,right=revealZone.Right,top=revealZone.Top,bottom=revealZone.Bottom};
        await main.Client.Call("remote-dock",new{id=dockId,dragging=drag,rect=rect});
      }catch{} // Short leases expire even if the UI or service restarts.
    }
    void ClearDock(){
      dockTimer.Stop();dockEdge=blockedEdge=null;
      if(dockMark!=null)dockMark.IsOpen=false;
      if(dockLight!=null)dockLight.Visibility=Visibility.Collapsed;
      ReserveEdge();
    }
    void BeginDrag(){
      var hwnd=new WindowInteropHelper(this).Handle;
      if(sidebarTimer.IsEnabled){
        FinishSidebarAnimation();
        if(SidebarCollapsed)SetSideWidth(0);
      }
      if(!GetWindowRect(hwnd,out dragStart)||!remoteCaption.CaptureMouse())return;
      dragArea=System.Windows.Forms.Screen.FromHandle(hwnd).WorkingArea;
      dragPointer=System.Windows.Forms.Cursor.Position;
      dragPosition=new System.Drawing.Point(dragStart.Left,dragStart.Top);
      dragging=true;
    }
    // Calculate against the original grab point, even when the pointer has
    // crossed onto another monitor. Exact contact has zero pressure.
    static string ClampDrag(System.Drawing.Rectangle work,int width,int height,ref int x,ref int y){
      int left=Math.Max(work.Left,Math.Min(x,work.Right-width));
      int top=Math.Max(work.Top,Math.Min(y,work.Bottom-height));
      int dx=x-left,dy=y-top;
      x=left;y=top;
      if(dx==0&&dy==0)return null;
      return Math.Abs(dx)>=Math.Abs(dy)?(dx<0?"left":"right"):(dy<0?"top":"bottom");
    }
    void TrackPressure(string edge){
      if(edge!=blockedEdge){
        blockedEdge=edge;armAt=Now+2;
        dockEdge=null;dockLight.Visibility=Visibility.Collapsed;
      }
      if(dragging&&edge!=null&&dockEdge==null&&Now>=armAt){
        dockEdge=edge;SweepDock();
      }
    }
    void MoveDrag(){
      if(Mouse.LeftButton!=MouseButtonState.Pressed){EndDrag(true);return;}
      DragTo(System.Windows.Forms.Cursor.Position);
    }
    void DragTo(System.Drawing.Point pointer){
      if(!moving){
        if(pointer==dragPointer)return;
        moving=true;dockEdge=blockedEdge=null;dockLight.Visibility=Visibility.Collapsed;
        ReserveEdge(true);dockTimer.Start();
      }
      int x=dragStart.Left+pointer.X-dragPointer.X,y=dragStart.Top+pointer.Y-dragPointer.Y;
      string edge=ClampDrag(dragArea,dragStart.Right-dragStart.Left,dragStart.Bottom-dragStart.Top,ref x,ref y);
      if(x!=dragPosition.X||y!=dragPosition.Y){
        dragPosition=new System.Drawing.Point(x,y);
        SetWindowPos(new WindowInteropHelper(this).Handle,IntPtr.Zero,x,y,0,0,0x15);
      }
      TrackPressure(edge);
    }
    void EndDrag(bool released){
      if(!dragging)return;
      dragging=false;
      if(remoteCaption.IsMouseCaptured)remoteCaption.ReleaseMouseCapture();
      if(!moving)return;
      moving=false;blockedEdge=null;titleBar.Touch();
      if(released&&dockEdge!=null){PositionDock();Used();}
      else ClearDock();
    }
    void PositionDock(){
      if(dockEdge==null||moving)return;
      var area=CurrentWorkArea();
      if(dockEdge=="left")Left=area.Left;
      if(dockEdge=="right")Left=area.Right-Width;
      if(dockEdge=="top")Top=area.Top;
      if(dockEdge=="bottom")Top=area.Bottom-Height;
      var scale=PresentationSource.FromVisual(this).CompositionTarget.TransformToDevice;
      double x=Left*scale.M11,y=Top*scale.M22,w=(Width-SideWidth)*scale.M11,h=Height*scale.M22;
      var monitor=System.Windows.Forms.Screen.FromHandle(new WindowInteropHelper(this).Handle);
      var work=monitor.WorkingArea;
      var bounds=monitor.Bounds;
      double dx=14*scale.M11,dy=14*scale.M22;
      if(dockEdge=="left"||dockEdge=="right"){
        y+=38*scale.M22;h-=BarHeight*scale.M22;
        markZone=new Rect(dockEdge=="left"?work.Left:work.Right-dx,y,dx,h);
        revealZone=dockEdge=="left"?new Rect(bounds.Left,y,work.Left+dx-bounds.Left,h):
          new Rect(work.Right-dx,y,bounds.Right-work.Right+dx,h);
      }else{
        markZone=new Rect(x,dockEdge=="top"?work.Top:work.Bottom-dy,w,dy);
        revealZone=dockEdge=="top"?new Rect(x,bounds.Top,w,work.Top+dy-bounds.Top):
          new Rect(x,work.Bottom-dy,w,bounds.Bottom-work.Bottom+dy);
      }
      ReserveEdge();
      if(folded)ShowDockMark();
    }
    void ShowDockMark(){
      if(dockMark!=null)dockMark.IsOpen=false;
      bool vertical=dockEdge=="left"||dockEdge=="right";
      var mark=new Border{Width=vertical?4:64,Height=vertical?64:4,CornerRadius=new CornerRadius(2),
        Background=MainWindow.Brush("#5B6BD5"),IsHitTestVisible=false};
      dockMark=new Popup{Child=mark,Placement=PlacementMode.AbsolutePoint,AllowsTransparency=true,StaysOpen=true,IsHitTestVisible=false};
      dockMark.Opened+=delegate{
        var source=PresentationSource.FromVisual(mark) as HwndSource;
        SizingRect bar;
        if(source==null||!GetWindowRect(source.Handle,out bar))return;
        double w=bar.Right-bar.Left,h=bar.Bottom-bar.Top;
        double x=vertical?(dockEdge=="left"?markZone.Left:markZone.Right-w):markZone.Left+(markZone.Width-w)/2;
        double y=!vertical?(dockEdge=="top"?markZone.Top:markZone.Bottom-h):markZone.Top+(markZone.Height-h)/2;
        SetWindowPos(source.Handle,IntPtr.Zero,(int)x,(int)y,0,0,0x215);
      };
      dockMark.IsOpen=true;
    }
    void SweepDock(){
      bool vertical=dockEdge=="left"||dockEdge=="right";
      dockLight.HorizontalAlignment=vertical?(dockEdge=="left"?HorizontalAlignment.Left:HorizontalAlignment.Right):HorizontalAlignment.Stretch;
      dockLight.VerticalAlignment=vertical?VerticalAlignment.Stretch:(dockEdge=="top"?VerticalAlignment.Top:VerticalAlignment.Bottom);
      dockLight.Width=vertical?5:double.NaN;dockLight.Height=vertical?double.NaN:5;
      var brush=new LinearGradientBrush{StartPoint=new Point(),EndPoint=vertical?new Point(0,1):new Point(1,0)};
      var slide=new TranslateTransform();brush.RelativeTransform=slide;
      brush.GradientStops.Add(new GradientStop(Colors.Transparent,0));
      brush.GradientStops.Add(new GradientStop(Color.FromRgb(91,107,213),.36));
      brush.GradientStops.Add(new GradientStop(Colors.White,.5));
      brush.GradientStops.Add(new GradientStop(Color.FromRgb(91,107,213),.64));
      brush.GradientStops.Add(new GradientStop(Colors.Transparent,1));
      dockLight.Background=brush;dockLight.Visibility=Visibility.Visible;
      var sweep=new DoubleAnimation(-1,1,TimeSpan.FromMilliseconds(850)){RepeatBehavior=new RepeatBehavior(2)};
      sweep.Completed+=delegate{dockLight.Visibility=Visibility.Collapsed;};
      slide.BeginAnimation(vertical?TranslateTransform.YProperty:TranslateTransform.XProperty,sweep);
    }
    void Used(){lastUse=Now;}
    internal async Task VerifyEdgeFold(){
      var area=CurrentWorkArea();double x=Left,y=Top;
      var work=new System.Drawing.Rectangle(-1000,20,1000,800);
      int px=-1000,py=20;
      if(ClampDrag(work,400,500,ref px,ref py)!=null)throw new Exception("Contact must not dock");
      px=-1050;py=12;
      if(ClampDrag(work,400,500,ref px,ref py)!="left"||px!=-1000||py!=20)throw new Exception("Drag escaped monitor");
      px=10;py=340;
      if(ClampDrag(work,400,500,ref px,ref py)!="right"||px!=-400||py!=320)throw new Exception("Right clamp failed");
      Left=area.Left;
      var hwnd=new WindowInteropHelper(this).Handle;
      dragArea=System.Windows.Forms.Screen.FromHandle(hwnd).WorkingArea;
      if(!GetWindowRect(hwnd,out dragStart))throw new Exception("Missing drag bounds");
      dragPosition=new System.Drawing.Point(dragStart.Left,dragStart.Top);
      dragPointer=dragPosition;dragging=true;
      DragTo(new System.Drawing.Point(dragPointer.X+dragArea.Width,dragPointer.Y+dragArea.Height));
      SizingRect actual;
      if(!GetWindowRect(hwnd,out actual)||actual.Right!=dragArea.Right||actual.Bottom!=dragArea.Bottom)
        throw new Exception("Remote drag escaped work area");
      DragTo(new System.Drawing.Point(dragPointer.X-100,dragPointer.Y));
      if(blockedEdge!="left"||dockEdge!=null)throw new Exception("Premature docking");
      EndDrag(true);
      armAt=Now-1;DockTick();
      if(dockEdge!=null)throw new Exception("Dock armed after release");
      dragging=moving=true;
      TrackPressure("top");armAt=Now-1;TrackPressure("bottom");
      if(dockEdge!=null)throw new Exception("Dwell carried between edges");
      TrackPressure("left");armAt=Now-1;TrackPressure("left");
      if(dockEdge!="left"||dockLight.Visibility!=Visibility.Visible)throw new Exception("Missing dock sweep");
      EndDrag(true);dockTimer.Start();
      lastUse=Now-9;CheckIdleFold(true,false);
      if(folded||Now-lastUse>1)throw new Exception("Stationary pointer must prevent folding");
      lastUse=Now-9;CheckIdleFold(false,false);await Task.Delay(350);
      if(!folded||IsVisible||!dockMark.IsOpen)throw new Exception("Idle dock failed");
      await Task.Delay(150);
      wasNear=false;
      CheckReveal(new Point(revealZone.Left+1,revealZone.Top+20));
      if(folded||!IsVisible||dockMark.IsOpen||Math.Abs(Left-area.Left)>1)throw new Exception("Edge reveal failed");
      foreach(string edge in new[]{"right","top","bottom"}){
        dragging=moving=true;TrackPressure(edge);armAt=Now-1;TrackPressure(edge);EndDrag(true);
        if(dockEdge!=edge)throw new Exception("Dock failed: "+edge);
      }
      ClearDock();Left=x;Top=y;
      await Task.Delay(210);
    }
    void CheckReveal(Point point){
      bool near=revealZone.Contains(point);
      if(near&&!wasNear)RevealDock();
      wasNear=near;
    }
    void DockTick(){
      if(Now>=renewAt)ReserveEdge(moving);
      if(dragging&&moving){MoveDrag();return;}
      if(moving||dockEdge==null||WindowState!=WindowState.Normal)return;
      var pos=System.Windows.Forms.Cursor.Position;
      var point=new Point(pos.X,pos.Y);
      bool near=revealZone.Contains(point);
      if(folded){CheckReveal(point);return;}
      CheckIdleFold(IsMouseOver,near);
    }
    void CheckIdleFold(bool hovering,bool near){
      if(hovering||Mouse.Captured!=null||heldButtons.Count!=0||forwardedKeys.Count!=0||showingModeDialog||!IsEnabled){
        Used();return;
      }
      if(Now-lastUse<8)return;
      folded=true;wasNear=near;ResetEdges();
      AnimateFold(true);
    }
    void AnimateFold(bool hide){
      var root=(FrameworkElement)Content;
      var scale=new ScaleTransform();
      root.RenderTransformOrigin=new Point(dockEdge=="left"?0:dockEdge=="right"?1:.5,dockEdge=="top"?0:dockEdge=="bottom"?1:.5);
      root.RenderTransform=scale;
      var motion=new DoubleAnimation(hide?1:.02,hide?.02:1,TimeSpan.FromMilliseconds(SystemParameters.ClientAreaAnimation?180:0)){
        EasingFunction=new CubicEase{EasingMode=hide?EasingMode.EaseIn:EasingMode.EaseOut}};
      motion.Completed+=delegate{
        if(root.RenderTransform!=scale||closed)return;
        if(hide&&folded){Hide();ShowDockMark();}
        root.RenderTransform=Transform.Identity;
      };
      scale.BeginAnimation(dockEdge=="left"||dockEdge=="right"?ScaleTransform.ScaleXProperty:ScaleTransform.ScaleYProperty,motion);
    }
    internal void RevealDock(){
      if(!folded)return;
      folded=false;if(dockMark!=null)dockMark.IsOpen=false;Used();
      ShowActivated=false;Show();ShowActivated=true;

      AnimateFold(false);
    }
    IntPtr ConstrainSize(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled) {
      if(msg==0x0084&&WindowState==WindowState.Normal&&!dragging){ // WM_NCHITTEST
        var p=PointFromScreen(new Point((short)lParam.ToInt64(),(short)(lParam.ToInt64()>>16)));
        double top=titleBar.Showing?0:38,bottom=ActualHeight-(keyBar!=null&&!keyBar.Showing?48:0);
        // Leave a usable pointer band inside the native resize handles.
        double grip=MacTarget?4:6;
        int horizontal=p.X<grip?-1:p.X>=ActualWidth-SideWidth-grip&&p.X<ActualWidth-SideWidth?1:0;
        int vertical=p.Y<top+grip?-1:p.Y>=bottom-grip?1:0;
        if(p.X<ActualWidth-SideWidth&&(horizontal!=0||vertical!=0)){
          handled=true;return new IntPtr(vertical<0?(horizontal==0?12:horizontal<0?13:14):vertical>0?(horizontal==0?15:horizontal<0?16:17):horizontal<0?10:11);
        }
      }
      if(msg==0x0231){
        dragArea=System.Windows.Forms.Screen.FromHandle(hwnd).WorkingArea;
        moving=true;ReserveEdge(true);dockTimer.Start();
      }
      // The system menu also offers Move. Keep that path inside the same work area.
      if(msg==0x0216&&moving&&!dragging){
        var rect=(SizingRect)Marshal.PtrToStructure(lParam,typeof(SizingRect));
        int width=rect.Right-rect.Left,height=rect.Bottom-rect.Top;
        ClampDrag(dragArea,width,height,ref rect.Left,ref rect.Top);
        rect.Right=rect.Left+width;rect.Bottom=rect.Top+height;
        dockEdge=null;
        Marshal.StructureToPtr(rect,lParam,false);handled=true;return new IntPtr(1);
      }
      if(msg==0x0232){
        moving=false;ClampWindow();titleBar.Touch();
        if(dockEdge!=null){PositionDock();Used();}else ClearDock();
      }
      if(msg==0x0021&&FixedAspect){handled=true;return new IntPtr(1);} // WM_MOUSEACTIVATE: deliver the activating click.
      if (msg != 0x0214 || !FixedAspect || screenFrame == null || screenFrame.ActualWidth < 1) return IntPtr.Zero;
      var r = (SizingRect)Marshal.PtrToStructure(lParam, typeof(SizingRect));
      var scale = PresentationSource.FromVisual(this).CompositionTarget.TransformToDevice;
      double extraW = (ActualWidth - screenFrame.ActualWidth + 2*screenFrame.Padding.Left) * scale.M11, extraH = (ActualHeight - screenFrame.ActualHeight + 2*screenFrame.Padding.Top) * scale.M22;
      int edge = wParam.ToInt32();
      double w = r.Right-r.Left, h = r.Bottom-r.Top;
      if (edge == 3 || edge == 6) w = (h-extraH)*screenRatio+extraW; else h = (w-extraW)/screenRatio+extraH;
      if (w < MinWidth*scale.M11) { w=MinWidth*scale.M11; h=(w-extraW)/screenRatio+extraH; }
      if (h < MinHeight*scale.M22) { h=MinHeight*scale.M22; w=(h-extraH)*screenRatio+extraW; }
      var area=System.Windows.Forms.Screen.FromHandle(hwnd).WorkingArea;
      double limit=Math.Min((area.Width-extraW)/screenRatio,area.Height-extraH);
      if(h-extraH>limit){h=limit+extraH;w=limit*screenRatio+extraW;}
      if (edge == 1 || edge == 4 || edge == 7) r.Left=r.Right-(int)Math.Round(w); else r.Right=r.Left+(int)Math.Round(w);
      if (edge == 3 || edge == 4 || edge == 5) r.Top=r.Bottom-(int)Math.Round(h); else r.Bottom=r.Top+(int)Math.Round(h);
      int dx=Math.Max(area.Left-r.Left,Math.Min(0,area.Right-r.Right)),dy=Math.Max(area.Top-r.Top,Math.Min(0,area.Bottom-r.Bottom));
      r.Left+=dx;r.Right+=dx;r.Top+=dy;r.Bottom+=dy;
      Marshal.StructureToPtr(r,lParam,false); handled=true; return new IntPtr(1);
    }
    static bool Terminal(string error) { return error.StartsWith("CONSENT_DENIED:") || error.StartsWith("CONTROL_ENDED:") || (error.StartsWith("CONTROL_CONFLICT:") && !error.Contains("正在切换控制") && !error.Contains("正在连接该设备的画面")); }
    void BuildRemoteTools(Grid outer,bool phone){
      var footer=new Grid();
      navigationExpand=WindowShell.CaptionButton("expand-right","展开侧栏",ToggleSidebar,true);
      navigationExpand.Width=28;navigationExpand.Margin=new Thickness(0);navigationExpand.Padding=new Thickness(0);
      navigationExpand.HorizontalAlignment=HorizontalAlignment.Right;
      Panel.SetZIndex(navigationExpand,1);
      footer.Children.Add(navigationExpand);
      navigationHotspot=new Border{Height=0,ClipToBounds=true,VerticalAlignment=VerticalAlignment.Bottom,Background=Brushes.Black,Child=footer};
      keyBar=new EdgeBar(this,navigationHotspot,false);
      var stats=new StackPanel{Width=58,HorizontalAlignment=HorizontalAlignment.Right,VerticalAlignment=VerticalAlignment.Bottom,Margin=new Thickness(3,8,3,6),ClipToBounds=true};
      foreach(var line in new[]{modeStat,codecStat,fpsStat,bitrateStat}){line.FontSize=10;line.TextAlignment=TextAlignment.Right;line.TextWrapping=TextWrapping.NoWrap;line.TextTrimming=TextTrimming.CharacterEllipsis;line.Margin=new Thickness(0,2,0,2);stats.Children.Add(line);}
      stats.SetBinding(FrameworkElement.ToolTipProperty,new System.Windows.Data.Binding("Text"){Source=status});
      var bar = new StackPanel { Orientation = Orientation.Vertical, HorizontalAlignment=HorizontalAlignment.Center, Margin = new Thickness(4,0,0,0) };HasRightToolbar = true;
      sidebar=new Grid{Width=64,HorizontalAlignment=HorizontalAlignment.Left,Background=VideoBrush("#D9000000")};
      sidebar.RowDefinitions.Add(new RowDefinition());sidebar.RowDefinitions.Add(new RowDefinition{Height=GridLength.Auto});
      bar.VerticalAlignment=VerticalAlignment.Center;bar.Margin=new Thickness(0);
      sidebar.Children.Add(new ScrollViewer{Content=bar,VerticalScrollBarVisibility=ScrollBarVisibility.Auto});
      if(!phone){Grid.SetRow(stats,1);sidebar.Children.Add(stats);}
      sidebar.IsHitTestVisible=false;sidebar.IsEnabled=false;
      sidebarClip=new Border{Width=0,ClipToBounds=true,Child=sidebar,HorizontalAlignment=HorizontalAlignment.Left,
        CornerRadius=new CornerRadius(14),Background=VideoBrush("#EE000000")};
      sideDock=new Grid{Width=64,MaxHeight=phone?276:300,Resources=Resources};
      sideDock.Children.Add(sidebarClip);
      sideDock.PreviewMouseDown+=delegate{Used();};
      sideDock.HorizontalAlignment=HorizontalAlignment.Right;
      sideDock.Margin=new Thickness(0,38,0,48);
      sideDock.VerticalAlignment=VerticalAlignment.Bottom;
      SizeChanged+=delegate{sideDock.Height=Math.Max(0,ActualHeight-BarHeight);};
      sideDock.SizeChanged+=delegate{sideDock.Clip=new RectangleGeometry(new Rect(0,0,64,sideDock.ActualHeight),16,16);};
      outer.Children.Add(sideDock);
      if(phone){
        PhoneTool(bar,"lock","锁屏");PhoneTool(bar,"volume-up","音量+");PhoneTool(bar,"volume-down","音量-");
        PhoneTool(bar,"panel","关闭屏幕亮度（触屏恢复）");PhoneTool(bar,"shake","摇一摇");
        PhoneTool(bar,"keep-bright","点击不降低屏幕亮度");
      }else{
        AddTool(bar, phone, "开始", "重新控制", () => Run(RestartControl));
        AddTool(bar, phone, "暂停", "停止键鼠控制，保留画面", () => Run(Release));
        AddTool(bar, phone, "粘贴", "粘贴共享剪贴板", () => Run(async () => { if (!controlling) throw new Exception(Locale.T("请先开始控制")); await main.Client.Call("paste", new { id = device.Id }); }));
        AddTool(bar, phone, "文字", "输入文本", TextDialog);
      }
      if (phone) {
        var keys = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center }; navigationKeys=keys;
        footer.Children.Add(keys);
        foreach (var key in new[] { new[] { "back", "‹", Locale.T("返回") }, new[] { "home", "○", Locale.T("主页") }, new[] { "recents", "□", Locale.T("最近任务") } }) {
          string action = key[0]; var button=MainWindow.Button(key[1],()=>Run(async()=>{await Send(new {kind="navigation",action=action});image.Focus();}));
          var icon = new System.Windows.Shapes.Path { Width=26, Height=26, Stretch=Stretch.Uniform, Stroke=VideoBrush("#C7CDD8"), StrokeThickness=2.4, StrokeLineJoin=PenLineJoin.Round, StrokeStartLineCap=PenLineCap.Round, StrokeEndLineCap=PenLineCap.Round };
          icon.Data = action=="back" ? Geometry.Parse("M 20,2 L 6,14 L 20,26") : action=="home" ? (Geometry)new EllipseGeometry(new Point(14,14),11,11) : new RectangleGeometry(new Rect(3,3,22,22),3,3);
          button.Content=icon;button.Width=64;button.Height=46;button.Padding=new Thickness(0);button.Margin=new Thickness(2,0,2,0);button.Background=Brushes.Transparent;button.BorderThickness=new Thickness(0);button.ToolTip=key[2];
          System.Windows.Automation.AutomationProperties.SetName(button,key[2]);keys.Children.Add(button);NavigationKeyCount++;
        }
      }
      sidebarTimer.Tick+=delegate{double t=Math.Min(1,sidebarClock.Elapsed.TotalMilliseconds/220);double eased=t*t*(3-2*t);ApplySidebarExtent(Math.Round(sidebarFrom+((SidebarCollapsed?0:64)-sidebarFrom)*eased));if(sidebarAnimationProbe!=null)sidebarAnimationProbe();if(t>=1){sidebarTimer.Stop();if(SidebarCollapsed)SetSideWidth(0);WindowSize.SaveRemote(this,WindowSize.RemoteFile(MainWindow.DataDir,device.Id));}};
    }
    // Mac sends a normalized hot spot when the cursor is not baked into the image.
    // Predict only on the controlling window. Never synthesize an input event here.
    System.Windows.Shapes.Path macCursor;
    readonly System.Diagnostics.Stopwatch cursorMotion = new System.Diagnostics.Stopwatch();
    void DrawMacCursor(Point p) {
      Canvas.SetLeft(macCursor,p.X);Canvas.SetTop(macCursor,p.Y);
    }
    void UpdateMacCursor(object frameData) {
      if(macCursor==null)return;
      double x=Json.Number(frameData,"cursorX",-1), y=Json.Number(frameData,"cursorY",-1);
      bool visible=x>=0&&x<=1&&y>=0&&y<=1;
      macCursor.Visibility=visible ? Visibility.Visible : Visibility.Collapsed;
      image.Cursor=visible && controlling && IsActive ? Cursors.None : null;
      if(visible && (!cursorMotion.IsRunning || cursorMotion.ElapsedMilliseconds>=65 || !controlling))
        DrawMacCursor(new Point(x*image.ActualWidth,y*image.ActualHeight));
    }
    public RemoteWindow(MainWindow owner, Device d) {
      CompositionTarget.Rendering+=PicturePresented;fpsTimer.Tick+=delegate{UpdateFPS();};fpsTimer.Start();Closed+=delegate{fpsTimer.Stop();CompositionTarget.Rendering-=PicturePresented;};
      SidebarCollapsed=true;main = owner; device = d; ShowInTaskbar = true; Title = Locale.T("桌面控制 · ") + d.Name; MinWidth = d.Platform=="android"?270:320; MinHeight = 360+BarHeight; Resources = owner.Resources; FontFamily = owner.FontFamily; Background = VideoBrush("#F5F8FE"); WindowStartupLocation = WindowStartupLocation.CenterScreen; FitScreen(d.Width, d.Height);
      Action languageChanged=delegate { Title=Locale.T("桌面控制 · ")+device.Name;modeStat.Text=controlling?Locale.T("正在控制"):Locale.T("仅查看");if(navigationExpand!=null){navigationExpand.ToolTip=SidebarCollapsed?Locale.T("展开侧栏"):Locale.T("收起侧栏");System.Windows.Automation.AutomationProperties.SetName(navigationExpand,(string)navigationExpand.ToolTip);} };
      Locale.Changed+=languageChanged;Closed+=delegate{Locale.Changed-=languageChanged;};
      bool phone = device.Platform == "android";
      // A fixed-aspect viewport is already constrained to the encoded pixel aspect.
      // Ignore JPEG DPI/SAR metadata, which otherwise adds false letterboxing.
      if(FixedAspect) image.Stretch=Stretch.Fill;
      InputMethod.SetIsInputMethodEnabled(image,false); // Physical keys are composed by the phone's IME.
      var shellRoot=new Grid();var dock=new Grid{ClipToBounds=true};shellRoot.Children.Add(dock);
      toastText.TextWrapping=TextWrapping.Wrap;toastText.TextAlignment=TextAlignment.Center;
      toast=new Border{Child=toastText,Background=VideoBrush("#E6202C43"),CornerRadius=new CornerRadius(10),
        HorizontalAlignment=HorizontalAlignment.Center,VerticalAlignment=VerticalAlignment.Bottom,MaxWidth=420,
        Padding=new Thickness(16,10,16,10),Margin=new Thickness(14,14,14,36),Visibility=Visibility.Collapsed,IsHitTestVisible=false};
      Panel.SetZIndex(toast,5);shellRoot.Children.Add(toast);
      toastTimer.Tick+=delegate{toastTimer.Stop();toast.Visibility=Visibility.Collapsed;};
      Closed+=delegate{toastTimer.Stop();};
      dockLight=new Border{IsHitTestVisible=false,Visibility=Visibility.Collapsed};
      shellRoot.Children.Add(dockLight);
      dockTimer.Tick+=delegate{DockTick();};
      PreviewKeyDown+=delegate{Used();};
      PreviewMouseDown+=delegate{Used();};
      PreviewMouseWheel+=delegate{Used();};
      Closing+=delegate{ClearDock();};
      var actions=new StackPanel{Orientation=Orientation.Horizontal};
      if(phone||MacTarget){
        Button more=null;var menu=new ContextMenu();
        Action<string,Action> add=(title,run)=>{var entry=new MenuItem{Header=Locale.T(title)};entry.Click+=delegate{run();};menu.Items.Add(entry);};
        add("重新控制",()=>Run(RestartControl));add("停止键鼠控制，保留画面",()=>Run(Release));
        add("粘贴共享剪贴板",()=>Run(async()=>{if(MacTarget&&!controlling)throw new Exception(Locale.T("请先开始控制"));await main.Client.Call("paste",new{id=device.Id});}));
        add("输入文本",TextDialog);
        if(phone)add("ADB 授权",()=>Run(async()=>{await main.Client.Call("adb-guide-open",new{id=device.Id});main.Show();main.Activate();}));
        more=MainWindow.Button("⋯",()=>{menu.PlacementTarget=more;menu.IsOpen=true;});more.ToolTip=Locale.T("更多操作");more.Width=28;more.Foreground=Brushes.White;more.Background=Brushes.Transparent;more.BorderThickness=new Thickness(0);more.Padding=new Thickness(0);
        actions.Children.Add(more);
      }
      var pictureFrame=WindowShell.Wrap(this,shellRoot,true,true,true,actions,caption=>remoteCaption=caption,true,ToggleRemoteZoom,BeginDrag);
      System.Windows.Shell.WindowChrome.SetWindowChrome(this,null);
      AllowsTransparency=true;Background=Brushes.Transparent;
      Content=null;
      viewer=new Grid();
      if(MacTarget)pictureFrame.BorderThickness=new Thickness(0);
      pictureFrame.Margin=new Thickness(0,38,0,BarHeight-38);
      viewer.Children.Add(pictureFrame);
      var outer=new Grid();outer.Children.Add(viewer);Content=outer;
      remoteCaption.MouseMove+=delegate{if(dragging)MoveDrag();};
      remoteCaption.MouseLeftButtonUp+=delegate{EndDrag(true);};
      remoteCaption.LostMouseCapture+=delegate{EndDrag(false);};
      ((Grid)remoteCaption.Parent).Children.Remove(remoteCaption);
      titleBar=new EdgeBar(this,remoteCaption,true);
      if(!MacTarget)BuildRemoteTools(outer,phone);

      StateChanged+=delegate{
        if(WindowState!=WindowState.Normal){ResetEdges();if(dockEdge!=null)ClearDock();}
      };
      PreviewMouseMove+=(s,e)=>{if(!previewPicture&&!moving&&e.LeftButton==MouseButtonState.Released)Edges(e.GetPosition(pictureFrame));};
      PreviewMouseDown+=(s,e)=>{if(!previewPicture)Edges(e.GetPosition(pictureFrame));};
      var statusProperty=System.ComponentModel.DependencyPropertyDescriptor.FromProperty(TextBlock.TextProperty,typeof(TextBlock));EventHandler statusChanged=delegate{statusVersion++;modeStat.Text=controlling?Locale.T("正在控制"):Locale.T("仅查看");UpdateStatusBanner();};statusProperty.AddValueChanged(status,statusChanged);Closed+=delegate{statusProperty.RemoveValueChanged(status,statusChanged);};
      var screen = new Grid();
      SourceInitialized += delegate { HwndSource.FromHwnd(new WindowInteropHelper(this).Handle).AddHook(ConstrainSize); };
      StateChanged += delegate { if (WindowState == WindowState.Maximized) { WindowState = WindowState.Normal; ToggleRemoteZoom(); } };
      var frame = new Border { Background = Brushes.Black, CornerRadius = new CornerRadius(phone ? 6 : 12), Child = image, ClipToBounds = true }; screenFrame=frame; screen.Children.Add(frame); dock.Children.Add(screen);
      if(MacTarget) {
        frame.Padding=new Thickness(MacInset);
        var pointers=new Canvas { Margin=new Thickness(MacInset), ClipToBounds=true, IsHitTestVisible=false };
        macCursor=new System.Windows.Shapes.Path { Data=Geometry.Parse("M0,0 L0,18 L5,13 L9,21 L12,19 L8,12 L15,12 Z"),
          Stroke=Brushes.Black, Fill=Brushes.White, StrokeThickness=1.2, Visibility=Visibility.Collapsed };
        pointers.Children.Add(macCursor);screen.Children.Add(pointers);
        image.MouseMove+=delegate(object sender,MouseEventArgs e) {
          if(!controlling || !IsActive || macCursor.Visibility!=Visibility.Visible)return;
          cursorMotion.Restart();DrawMacCursor(e.GetPosition(image));
        };
        Deactivated+=delegate{image.Cursor=null;};
      }
      if (phone) {
        screen.Children.Add(CreateDisplayOverlay());
        displayTimer.Tick += async delegate { await RefreshPhoneDisplay(); };
        Loaded += delegate { displayTimer.Start(); Run(RefreshPhoneDisplay); };
        Closed += delegate { displayTimer.Stop(); };
      }
      var connection = new StackPanel(); status.TextWrapping=TextWrapping.Wrap;status.TextTrimming=TextTrimming.None;status.Margin=new Thickness(0,0,0,10);System.Windows.Automation.AutomationProperties.SetLiveSetting(status,System.Windows.Automation.AutomationLiveSetting.Assertive);connection.Children.Add(status);
      var recover=new StackPanel{Orientation=Orientation.Horizontal};retryControlButton=MainWindow.LButton("重试",()=>Run(RestartControl));retryControlButton.Margin=new Thickness(0,0,8,0);recover.Children.Add(retryControlButton);recover.Children.Add(MainWindow.LButton("结束",Close));connection.Children.Add(recover);
      statusBanner=new Border{Child=connection,Background=VideoBrush("#E6232934"),Padding=new Thickness(16),CornerRadius=new CornerRadius(12),Margin=new Thickness(12),VerticalAlignment=VerticalAlignment.Top,HorizontalAlignment=HorizontalAlignment.Stretch};Panel.SetZIndex(statusBanner,3);dock.Children.Add(statusBanner);UpdateStatusBanner();

      Closing+=delegate{ResetEdges();FinishSidebarAnimation();};
      Loaded += async delegate { if(!loadingGeometry)return;UpdateLayout();FitScreen(d.Width,d.Height);string file=WindowSize.RemoteFile(MainWindow.DataDir,device.Id);restoredGeometry=WindowSize.RestoreRemote(this,file);if(!restoredGeometry){int others=Application.Current.Windows.OfType<RemoteWindow>().Count(w=>w!=this&&w.IsLoaded);Left+=28*others;Top+=28*others;}ClampWindow();loadingGeometry=false;WindowSize.AttachRemote(this,file); frameTask=Frames(); await frameTask; };
      Closed += async delegate { main.RemoteClosing(Completion);closed = true; wantsControl=false;sessionVersion++;pendingMove=null;try { try { await main.Client.Call("adb-guide-cancel",new {id=device.Id}); await main.Client.Call("access-cancel",new {id=device.Id}); } catch {} try { await main.Client.Call("stream-close", new { id = device.Id }); } catch { } if(prepareCompletion!=null)await prepareCompletion.Task;try{await frameTask;}catch{}await inputs;await Release(); } finally { closeCompletion.TrySetResult(null); } };
      Deactivated += async delegate {
        EndDrag(false);if(!previewPicture)ResetEdges();
        if(phone){
          pendingMove=null;image.ReleaseMouseCapture();
          var keys=forwardedKeys.ToArray();forwardedKeys.Clear();
          foreach(var code in keys)await Send(new{kind="key",code=code,down=false});
          foreach(var b in heldButtons.ToArray()){heldButtons.Remove(b);await Send(new{kind="button",button=b,down=false});}
          return;
        }
        if (controlling && !showingModeDialog) { bool resume=wantsControl;await Release();resumeOnActivate=resume;if(IsActive)await ResumeAfterFocus(); } };
      Activated += async delegate {
        foreach(var other in Application.Current.Windows.OfType<RemoteWindow>().Where(w=>w!=this&&w.controlling&&!w.showingModeDialog).ToArray()){
          bool resume=other.wantsControl;var release=other.Release();other.resumeOnActivate=resume;await release;
        }
        if(IsActive)await ResumeAfterFocus();
      };
      // Keep focus and drag capture on the image. Captured events bubble to the border.
      FrameworkElement pointerSurface=MacTarget?(FrameworkElement)frame:image;
      pointerSurface.MouseMove += delegate(object sender, MouseEventArgs e) { if (controlling&&IsActive) { pendingMove = Coordinates(e.GetPosition(image)); FlushMove(); } };
      pointerSurface.MouseDown += async delegate(object sender, MouseButtonEventArgs e) {
        var position=Coordinates(e.GetPosition(image));if(position==null)return;
        e.Handled=true;image.Focus();image.CaptureMouse();
        int button=MouseButton(e.ChangedButton);
        pressReady=Press(position,button,pressReady);
        await pressReady;
      };
      pointerSurface.MouseUp += async delegate(object sender, MouseButtonEventArgs e) {
        var position=Coordinates(e.GetPosition(image));int button=MouseButton(e.ChangedButton);
        e.Handled=true;await pressReady;
        if(heldButtons.Remove(button))await SendButton(position,button,false);
        image.ReleaseMouseCapture();
      };
      pointerSurface.MouseWheel += async delegate(object sender, MouseWheelEventArgs e) { if (!controlling) return; e.Handled = true; await Send(new { kind = "wheel", delta = Math.Max(-2400, Math.Min(2400, e.Delta)) }); };
      if(MacTarget)pointerSurface.MouseLeave+=(s,e)=>{
        // A fast move can jump over the entire inset between pointer samples.
        Point p=e.GetPosition(image);
        if(controlling&&IsActive&&!moving&&!dragging&&!image.IsMouseCaptured&&
          (p.X<=0||p.X>=image.ActualWidth||p.Y<=0||p.Y>=image.ActualHeight)){
          pendingMove=Coordinates(p);FlushMove();
        }
      };
      image.PreviewKeyDown += async delegate(object sender, KeyEventArgs e) {
        if (!controlling) return; e.Handled = true; var key = PhysicalKey(e);
        if (key == Key.V && (Keyboard.Modifiers & (ModifierKeys.Control | ModifierKeys.Windows)) != 0) { if (!e.IsRepeat) Run(async () => { await main.Client.Call("paste", new { id = device.Id }); }); return; }
        string code = KeyCode(key); if (code != null) {forwardedKeys.Add(code);await Send(new { kind = "key", code = code, down = true });}
      };
      image.PreviewKeyUp += async delegate(object sender, KeyEventArgs e) { e.Handled = true; string code = KeyCode(PhysicalKey(e)); if (code != null && forwardedKeys.Remove(code)) await Send(new { kind = "key", code = code, down = false }); };
      image.LostKeyboardFocus += async delegate { var keys=new List<string>(forwardedKeys);forwardedKeys.Clear();foreach(var code in keys)await Send(new {kind="key",code=code,down=false}); };
    }
    static Key PhysicalKey(KeyEventArgs e) { return e.Key==Key.System?e.SystemKey:e.Key==Key.ImeProcessed?e.ImeProcessedKey:e.Key==Key.DeadCharProcessed?e.DeadCharProcessedKey:e.Key; }
    void AddTool(StackPanel panel, bool compact, string label, string tooltip, Action action) {
      var button = MainWindow.Button("", action);
      var caption=UiLocale.Content(compact ? label : tooltip == "输入文本" ? tooltip : label == "开始" ? "重新控制" : label == "暂停" ? "停止控制" : "粘贴");caption.TextAlignment=TextAlignment.Center;button.Content=caption;button.MaxWidth=60;
      UiLocale.Bind(button,FrameworkElement.ToolTipProperty,tooltip); button.Padding = compact ? new Thickness(0) : new Thickness(4, 8, 4, 8); button.Margin = compact ? new Thickness(0, 0, 0, 4) : new Thickness(0, 0, 8, 0);
      button.Foreground=VideoBrush("#CDD3DE");button.Background=VideoBrush("#171A20");
      if (compact) { button.Width = 44; button.Height = 40; button.FontSize = label.Length == 1 ? 23 : 11; button.Background = Brushes.Transparent; button.BorderThickness = new Thickness(0); }
      UiLocale.Bind(button,System.Windows.Automation.AutomationProperties.NameProperty,tooltip); panel.Children.Add(button);
    }
    async Task ResumeAfterFocus() { if(!resumeOnActivate||closed||conflict)return;resumeOnActivate=false;wantsControl=true;retryAt=DateTime.MinValue;await BeginControl(); }
    internal Task RetryFailedControl() {
      return statusBanner.Visibility == Visibility.Visible && (!controlling || image.Source == null)
        ? RestartControl() : Task.FromResult(0);
    }
    async Task RestartControl() {
      if(preparing || restarting || closed)return;
      restarting=true;
      status.Text=Locale.T("正在重新连接设备…");
      UpdateStatusBanner();
      try {
        await Release();
        await main.Client.Call("stream-close", new { id=device.Id });
        if(closed)return;
        streamRevision++;
        image.Source=null;
        resumeOnActivate=false;freshRequest=true;wantsControl=true;prepared=false;ControlRequested=false;
        fallbackAccepted=false;conflict=false;inputFailure=null;retryAt=DateTime.MinValue;
      } finally { restarting=false;UpdateStatusBanner(); }
      await BeginControl();
    }
    public void ResumeFallback(bool accepted) { controlling = false; fallbackAccepted = accepted; wantsControl = accepted; ControlRequested = false; retryAt = DateTime.MinValue; }
    public void CancelAdbGuide() { wantsControl=false; prepared=false; controlling=false; resumeOnActivate=false; sessionVersion++; inputFailure=null; ShowTransientStatus(Locale.T("已取消连接 · 点击重新控制可再次连接")); }
    int MouseButton(System.Windows.Input.MouseButton button) { return button == System.Windows.Input.MouseButton.Right ? 2 : button == System.Windows.Input.MouseButton.Middle ? 1 : 0; }
    static int FrameWidth(ImageSource frame) { return frame is D3DImage ? ((D3DImage)frame).PixelWidth : ((BitmapSource)frame).PixelWidth; }
    static int FrameHeight(ImageSource frame) { return frame is D3DImage ? ((D3DImage)frame).PixelHeight : ((BitmapSource)frame).PixelHeight; }
    object Coordinates(Point p) {
      var bitmap = image.Source; if (bitmap == null) return null;
      if(FixedAspect&&image.ActualWidth>0&&image.ActualHeight>0)
        return new{kind="move",x=Math.Max(0,Math.Min(1,p.X/image.ActualWidth)),y=Math.Max(0,Math.Min(1,p.Y/image.ActualHeight))};
      int pw=FrameWidth(bitmap),ph=FrameHeight(bitmap);
      if(pw<=0 || ph<=0)return null;
      double scale = Math.Min(image.ActualWidth / pw, image.ActualHeight / ph);
      double width = pw * scale, height = ph * scale, left = (image.ActualWidth - width) / 2, top = (image.ActualHeight - height) / 2;
      if (width <= 0 || height <= 0 || (!image.IsMouseCaptured && (p.X < left || p.Y < top || p.X > left + width || p.Y > top + height))) return null;
      return new { kind = "move", x = Math.Max(0, Math.Min(1, (p.X - left) / width)), y = Math.Max(0, Math.Min(1, (p.Y - top) / height)) };
    }
    internal bool VisibleStatusForTest { get { return statusBanner!=null && statusBanner.Visibility==Visibility.Visible && status.Parent!=null; } }
    void UpdateStatusBanner() {
      if(statusBanner==null)return;
      bool healthy=image.Source!=null && (status.Text.StartsWith(Locale.T("正在控制")) || status.Text.StartsWith(Locale.T("仅查看")));
      statusBanner.Visibility=previewPicture || closed || string.IsNullOrWhiteSpace(status.Text) || healthy?Visibility.Collapsed:Visibility.Visible;
      retryControlButton.IsEnabled=!preparing && !restarting;
    }
    void ShowTransientStatus(string message) {
      if(closed)return;status.Text=message;int version=++statusVersion;
      var timer=new System.Windows.Threading.DispatcherTimer{Interval=TimeSpan.FromSeconds(10)};
      timer.Tick+=delegate{timer.Stop();if(!closed && version==statusVersion){status.Text="";status.ToolTip=null;UpdateStatusBanner();}};timer.Start();
    }
    async void Run(Func<Task> action) { int version=sessionVersion;try { await action(); } catch (Exception ex) { if(!closed && version==sessionVersion)status.Text = MainWindow.DisplayError(ex.Message); } }

    Border CreateDisplayOverlay() {
      var panel = new StackPanel();
      var icon = (Viewbox)WindowShell.Glyph("lock", 32);
      ((System.Windows.Shapes.Path)icon.Child).Stroke = VideoBrush("#D7DCE5");
      icon.Margin = new Thickness(0, 0, 0, 8);
      panel.Children.Add(icon);
      lockTitle = VideoText(Locale.T("设备已锁屏"), 17);
      lockTitle.FontWeight = FontWeights.SemiBold;
      lockTitle.TextAlignment = TextAlignment.Center;
      panel.Children.Add(lockTitle);
      wakePhone = MainWindow.LButton("点击亮屏", () => Run(WakePhone));
      wakePhone.Margin = new Thickness(0, 12, 0, 10);
      panel.Children.Add(wakePhone);
      var hint = VideoText("", 11, "#B8C2D2");
      UiLocale.Bind(hint, TextBlock.TextProperty, "可在设置中开启控制期间禁止自动锁定");
      hint.TextAlignment = TextAlignment.Center;
      hint.TextWrapping = TextWrapping.Wrap;
      hint.MaxWidth = 205;
      panel.Children.Add(hint);
      wakeError = VideoText("", 11, "#FFBC91");
      wakeError.TextAlignment = TextAlignment.Center;
      wakeError.TextWrapping = TextWrapping.Wrap;
      wakeError.MaxWidth = 205;
      panel.Children.Add(wakeError);
      lockOverlay = new Border { Child = panel, Background = VideoBrush("#F0232934"), CornerRadius = new CornerRadius(12),
        HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
        Padding = new Thickness(16), Margin = new Thickness(8), Visibility = Visibility.Collapsed };
      Panel.SetZIndex(lockOverlay, 1);
      return lockOverlay;
    }

    void ApplyPhoneDisplay(object state) {
      if(state!=null){
        keepBright=Json.Flag(state,"keepBright");
        bool tools=Json.Flag(state,"tools"),panel=Json.Flag(state,"panelSupported");
        int count=0;
        foreach(var item in phoneTools){
          string op=item.Key;var button=item.Value;
          bool visible=tools&&(op=="shake"?Json.Flag(state,"shakeSupported"):op=="panel"||op=="keep-bright"?panel:true);
          button.Visibility=visible?Visibility.Visible:Visibility.Collapsed;
          if(visible)count++;
          bool active=op=="panel"?Json.Flag(state,"panelDark"):op=="keep-bright"&&keepBright;
          var indicator=(Border)button.Tag;
          if(active!=(indicator.Visibility==Visibility.Visible)){
            indicator.Visibility=active?Visibility.Visible:Visibility.Hidden;
            button.Background=active?VideoBrush("#5B6BD5"):Brushes.Transparent;
            indicator.Background=button.IsMouseOver?MainWindow.Brush("#5B6BD5"):Brushes.White;
          }
        }
        if(count==0&&!SidebarCollapsed)ToggleSidebar();
        sideDock.MaxHeight=count*40+24;
      }
      bool interactive = Json.Flag(state, "interactive"), locked = Json.Flag(state, "locked");
      bool supported = Json.Flag(state, "supported");
      if (interactive) { phoneWakeGraceUntil = 0; wakeError.Text = ""; }
      lockOverlay.Visibility = supported && !interactive && !displayActionPending && frameClock.Elapsed.TotalSeconds >= phoneWakeGraceUntil
        ? Visibility.Visible : Visibility.Collapsed;
      lockTitle.Text = Locale.T(locked ? "设备已锁屏" : "手机屏幕已关闭");
    }

    internal void VerifyPhoneDisplay() {
      var asleep = new Dictionary<string, object>{{"supported",true},{"locked",true},{"interactive",false},{"canControl",false}};
      ApplyPhoneDisplay(asleep);
      if(lockOverlay.Visibility!=Visibility.Visible || !wakePhone.IsEnabled)
        throw new Exception("A sleeping phone must offer wake even when its control lease was released on blur");
      phoneWakeGraceUntil = frameClock.Elapsed.TotalSeconds + 2;
      ApplyPhoneDisplay(asleep);
      if(lockOverlay.Visibility!=Visibility.Collapsed)
        throw new Exception("A stale screen-off status must not reopen the wake prompt");
      ApplyPhoneDisplay(new Dictionary<string, object>{{"supported",true},{"locked",true},
        {"interactive",true},{"canControl",true}});
      if(lockOverlay.Visibility!=Visibility.Collapsed)
        throw new Exception("The wake prompt must stay hidden once the system lock screen lights up");
      ApplyPhoneDisplay(asleep);
      if(lockOverlay.Visibility!=Visibility.Visible)
        throw new Exception("The next screen-off event must reopen the wake prompt");
      if(navigationExpand.Visibility!=Visibility.Visible||phoneTools.Values.Any(b=>b.Visibility==Visibility.Visible))
        throw new Exception("Missing capabilities must hide individual tools only");
      navigationExpand.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
      if(!SidebarCollapsed||toast.Visibility!=Visibility.Visible)throw new Exception("Unavailable tools need an inline explanation");
      toastTimer.Stop();toast.Visibility=Visibility.Collapsed;
      ApplyPhoneDisplay(new Dictionary<string, object>{{"tools",true},{"panelSupported",true},{"keepBright",true},{"panelDark",true}});
      if(phoneTools["shake"].Visibility!=Visibility.Collapsed||((Border)phoneTools["panel"].Tag).Visibility!=Visibility.Visible||
         ((Border)phoneTools["keep-bright"].Tag).Visibility!=Visibility.Visible)throw new Exception("Phone tool state missing");
      ApplyPhoneDisplay(new Dictionary<string, object>{{"tools",true},{"panelSupported",true}});
      if(((Border)phoneTools["keep-bright"].Tag).Visibility==Visibility.Visible)throw new Exception("Stale tool state");
      ApplyPhoneDisplay(null);
    }

    async Task RefreshPhoneDisplay() {
      if (closed || displayPollPending || displayActionPending || !main.Client.IsRunning) return;
      displayPollPending = true;
      int revision = displayRevision;
      try {
        var state = await main.Client.Call("remote-display", new { id = device.Id, operation = "status" });
        if (!closed && revision == displayRevision) ApplyPhoneDisplay(state);
      } catch {
        if (!closed && revision == displayRevision) ApplyPhoneDisplay(null);
      } finally { displayPollPending = false; }
    }

    async Task WakePhone() {
      if (closed || displayActionPending) return;
      displayActionPending = true;
      displayRevision++;
      lockOverlay.Visibility = Visibility.Collapsed;
      wakeError.Text = "";
      try {
        await releaseTask;
        await inputs;
        if (closed) return;
        if (!controlling && !conflict) {
          wantsControl = true;
          resumeOnActivate = false;
          retryAt = DateTime.MinValue;
          if (preparing) await prepareCompletion.Task;
          else await BeginControl();
        }
        if (closed) return;
        var state = await main.Client.Call("remote-display", new { id = device.Id, operation = "wake" });
        if (!closed) {
          displayActionPending = false;
          phoneWakeGraceUntil = frameClock.Elapsed.TotalSeconds + 2;
          ApplyPhoneDisplay(state);
        }
      } catch (Exception ex) {
        if (!closed) wakeError.Text = MainWindow.DisplayError(ex.Message);
      } finally { displayActionPending = false; }
    }
    Rect CurrentWorkArea(){
      var monitor=System.Windows.Forms.Screen.FromHandle(new WindowInteropHelper(this).Handle);
      var source=PresentationSource.FromVisual(this);
      var matrix=source==null?Matrix.Identity:source.CompositionTarget.TransformFromDevice;
      var work=monitor.WorkingArea;
      return new Rect(work.Left*matrix.M11,work.Top*matrix.M22,work.Width*matrix.M11,work.Height*matrix.M22);
    }
    Rect? beforeZoom;
    void ToggleRemoteZoom(){
      ResetEdges();
      if(beforeZoom.HasValue){
        Rect original=beforeZoom.Value;beforeZoom=null;
        Width=original.Width;Height=original.Height;Top=original.Top;Left=original.Left;
      }else{
        beforeZoom=new Rect(Left,Top,Width,Height);
        var area=CurrentWorkArea();
        double h=area.Height-BarHeight;
        Width=FixedAspect?Math.Min(area.Width,(h-FrameInsets)*screenRatio+FrameInsets+SideWidth):area.Width;
        Height=FixedAspect?Math.Min(h,(Width-SideWidth-FrameInsets)/screenRatio+FrameInsets)+BarHeight:area.Height;
        Left=area.Left+(area.Width-Width)/2;Top=area.Top+(area.Height-Height)/2;
      }
      ClampWindow();
      PositionDock();
    }
    void ClampWindow(){if(IsLoaded)ClampWindow(CurrentWorkArea());}
    void ClampWindow(Rect area){
      if(!IsLoaded||WindowState!=WindowState.Normal)return;
      if(MacTarget){
        // Older desktop windows could be saved at any aspect ratio.
        double available=Math.Min(area.Width-FrameInsets,(area.Height-BarHeight-FrameInsets)*screenRatio);
        double minimum=Math.Max(MinWidth-FrameInsets,(MinHeight-BarHeight-FrameInsets)*screenRatio);
        double w=Math.Min(available,Math.Max(minimum,Math.Min(Width-FrameInsets,(Height-BarHeight-FrameInsets)*screenRatio)));
        Width=w+FrameInsets;Height=w/screenRatio+BarHeight+FrameInsets;
      }else if(device.Platform=="android"){
        if(Width>area.Width)Height=(area.Width-SideWidth-2)/screenRatio+2+BarHeight;
        if(Height>area.Height)Width=(area.Height-BarHeight-2)*screenRatio+2+SideWidth;
      }
      Width=Math.Min(Width,area.Width);Height=Math.Min(Height,area.Height);
      if(!double.IsNaN(Left))Left=Math.Max(area.Left,Math.Min(Left,area.Right-Width));
      if(!double.IsNaN(Top))Top=Math.Max(area.Top,Math.Min(Top,area.Bottom-Height));
    }
    void FitScreen(double width, double height) {
      if (width < 1 || height < 1 || double.IsNaN(width) || double.IsNaN(height)) { width = 1280; height = 720; }
      beforeZoom=null;ResetEdges();if(IsLoaded)UpdateLayout();
      bool rotating=device.Platform=="android"&&IsLoaded&&(screenRatio>1)!=(width>height);
      double oldWidth=Width,oldHeight=Height;
      screenRatio = width/height;
      var monitor=System.Windows.Forms.Screen.FromHandle(new WindowInteropHelper(IsLoaded?(Window)this:main).Handle);
      var source=PresentationSource.FromVisual(IsLoaded?(System.Windows.Media.Visual)this:main);var dpi=source==null?Matrix.Identity:source.CompositionTarget.TransformFromDevice;
      var work=monitor.WorkingArea;var area=new Rect(work.Left*dpi.M11,work.Top*dpi.M22,work.Width*dpi.M11,work.Height*dpi.M22);
      double defaultExtent=.8*Math.Min(monitor.Bounds.Width*dpi.M11,monitor.Bounds.Height*dpi.M22);
      bool phone = device.Platform == "android"; double chrome=BarHeight+FrameInsets,horizontal=SideWidth+FrameInsets;
      double desiredHeight=(restoredGeometry||fitted)?Height-chrome:Math.Min(defaultExtent,area.Height-24)-chrome;
      double widthLimit=(restoredGeometry||fitted)?area.Width-24:Math.Min(area.Width-24,defaultExtent);
      if(rotating){desiredHeight=oldWidth-horizontal;widthLimit=Math.Min(oldHeight-chrome+horizontal,area.Width);}
      double scale = Math.Min((widthLimit-horizontal) / width, Math.Min(area.Height-chrome-24,desiredHeight) / height);
      if(FixedAspect){
        MinWidth=Math.Min((phone?270:320)+SideWidth,area.Width-24);MinHeight=Math.Min((screenRatio>1?180:360)+BarHeight,area.Height-24);
        double maxScale=Math.Min((area.Width-(rotating?0:24)-horizontal)/width,(area.Height-24-chrome)/height);
        scale=Math.Min(maxScale,Math.Max(scale,Math.Max((MinWidth-horizontal)/width,(MinHeight-chrome)/height)));
        MinHeight=Math.Min(MinHeight,height*scale+chrome);MinWidth=Math.Min(MinWidth,width*scale+horizontal);
      }
      Width=Math.Max(MinWidth,width*scale+horizontal);Height=Math.Max(MinHeight,height*scale+chrome);
      if(rotating){Left+=(oldWidth-Width)/2;Top+=(oldHeight-Height)/2;}
      ClampWindow(area);
      PositionDock();
    }
    async Task BeginControl() {
      // The target accepts one input source and this computer drives one target
      // at a time. With several remote windows open, only the one in front may
      // take control; the others keep their picture and resume when activated.
      if (!IsActive && !showingModeDialog && Application.Current.Windows.OfType<RemoteWindow>().Any(w=>w!=this&&!w.closed)) { if (wantsControl && prepared && !controlling && !preparing) { wantsControl=false; resumeOnActivate=true; } return; }
      if (closed || preparing || restarting || !inputs.IsCompleted || !releaseTask.IsCompleted || controlling || !wantsControl || main.HandlingFallback || DateTime.UtcNow < retryAt) return;
      if (device.Platform == "android" && main.InputMode(device.Id) == "accessibility-limited" && !fallbackAccepted) {
        showingModeDialog = true; try { fallbackAccepted = main.ConfirmInputMode(device, this); } finally { showingModeDialog = false; }
        if (!fallbackAccepted) { wantsControl = false; ShowTransientStatus(Locale.T("备用控制未启用 · 可从右侧 ADB 开启增强控制")); return; }
      }
      int version = sessionVersion; retryAt = DateTime.UtcNow.AddMilliseconds(500);
      bool fresh = freshRequest; ControlRequested = true;
      preparing=true;UpdateStatusBanner();prepareCompletion=new TaskCompletionSource<object>();
      try { await main.Client.Call("control", new { id = device.Id, capture = false, screen = true, newSession = fresh, fallbackAccepted = fallbackAccepted }); if (closed || !wantsControl || version != sessionVersion) { await main.Client.Call("release", new {id=device.Id}); return; } freshRequest=false; controlling = true; acquiredAt=DateTime.UtcNow; prepared=true; inputFailure=null; status.Text = Locale.T("正在控制 · 点击画面后输入"); image.Focus(); }
      catch (Exception ex) { if(closed || version!=sessionVersion)return;if(ex.Message.StartsWith("CONSENT_") || ex.Message.StartsWith("PERMISSION_")) freshRequest=false; prepared=false; status.Text = MainWindow.DisplayError(ex.Message); if(!Terminal(ex.Message) && !ex.Message.StartsWith("CONSENT_") && !ex.Message.StartsWith("PERMISSION_") && !ex.Message.StartsWith("ADB_SETUP_REQUIRED:")) status.Text=Locale.T("正在重新连接 · ")+status.Text; if (Terminal(ex.Message)) { conflict = true; wantsControl = false; } }
      finally { preparing=false;UpdateStatusBanner();prepareCompletion.TrySetResult(null); }
    }
    // Resolve only the application's local runtime. All calls are made on
    // the window dispatcher. D3DImage holds its own back-buffer reference.
    static class GpuApi {
      [DllImport("kernel32.dll", CharSet=CharSet.Unicode, SetLastError=true)]
      static extern IntPtr LoadLibraryEx(string path,IntPtr file,uint flags);
      [DllImport("kernel32.dll", ExactSpelling=true)]
      static extern IntPtr GetProcAddress(IntPtr module,string symbol);
      [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr OpenFn(IntPtr window,IntPtr pixels,int width,int height);
      [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr UploadFn(IntPtr handle);
      [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate void CloseFn(IntPtr handle);
      [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr SharedFn(IntPtr handle,uint token);
      internal static readonly SharedFn Shared;
      internal static readonly OpenFn Open;
      internal static readonly UploadFn Upload;
      internal static readonly CloseFn Close;
      static GpuApi() {
        var file=System.IO.Path.Combine(MainWindow.Root,"runtime","lanlink_core.dll");
        var module=LoadLibraryEx(file,IntPtr.Zero,0x900);
        if(module==IntPtr.Zero)throw new DllNotFoundException(file);
        Open=(OpenFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(module,"ll_surface_open"),typeof(OpenFn));
        var shared=GetProcAddress(module,"ll_surface_shared");
        if(shared!=IntPtr.Zero)Shared=(SharedFn)Marshal.GetDelegateForFunctionPointer(shared,typeof(SharedFn));
        Upload=(UploadFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(module,"ll_surface_upload"),typeof(UploadFn));
        Close=(CloseFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(module,"ll_surface_close"),typeof(CloseFn));
      }
    }
    sealed class VideoTexture : D3DImage {
      internal void VerifyPixel(int expected) {
        var pixel=new byte[4];
        var snapshot=CopyBackBuffer();
        if(snapshot==null)throw new InvalidOperationException("No Direct3D back buffer");
        snapshot.CopyPixels(new Int32Rect(0,0,1,1),pixel,4,0);
        if((BitConverter.ToInt32(pixel,0)&0xffffff)!=expected)
          throw new InvalidOperationException("Unexpected Direct3D pixel");
      }
    }
    sealed class VideoSurface : IDisposable {
      const int Capacity = 4096 * 2048 * 4;
      readonly MemoryMappedFile mapping;
      readonly MemoryMappedViewAccessor view;
      WriteableBitmap bitmap;
      public readonly string Name = @"Local\LanLinkVideo-" + Guid.NewGuid().ToString("N");

      readonly IntPtr window;
      bool gpu=Environment.GetEnvironmentVariable("LANLINK_VIDEO_ENGINE")=="gpu";
      IntPtr adapter;
      VideoTexture texture;
      public VideoSurface(IntPtr windowHandle) {
        window=windowHandle;
        mapping = MemoryMappedFile.CreateNew(Name, Capacity);
        try { view = mapping.CreateViewAccessor(0, Capacity, MemoryMappedFileAccess.Read); }
        catch { mapping.Dispose(); throw; }
      }
      void Detach() {
        if(adapter==IntPtr.Zero)return;
        try {
          texture.Lock();
          try {texture.SetBackBuffer(D3DResourceType.IDirect3DSurface9,IntPtr.Zero);}
          finally {texture.Unlock();}
        } finally {GpuApi.Close(adapter);adapter=IntPtr.Zero;texture=null;}
      }
      ImageSource Upload(int width,int height,uint token=0) {
        if(texture!=null && (texture.PixelWidth!=width || texture.PixelHeight!=height))Detach();
        if(adapter==IntPtr.Zero) {
          texture=new VideoTexture();
          adapter=GpuApi.Open(window,view.SafeMemoryMappedViewHandle.DangerousGetHandle(),width,height);
          if(adapter==IntPtr.Zero)throw new InvalidOperationException("Direct3D initialization failed");
        }
        if(!texture.IsFrontBufferAvailable)throw new InvalidOperationException("Direct3D surface unavailable");
        texture.Lock();
        try {
          IntPtr target=token==0 ? GpuApi.Upload(adapter) : GpuApi.Shared==null ? IntPtr.Zero : GpuApi.Shared(adapter,token);
          if(target==IntPtr.Zero)throw new InvalidOperationException("Direct3D upload failed");
          texture.SetBackBuffer(D3DResourceType.IDirect3DSurface9,target);
          texture.AddDirtyRect(new Int32Rect(0,0,width,height));
        } finally {texture.Unlock();}
        return texture;
      }
      public ImageSource Present(object frame) {
        int width = (int)Json.Number(frame,"width",0), height = (int)Json.Number(frame,"height",0);
        if (width < 1 || height < 1 || width > 4096 || height > 4096 || (long)width * height * 4 > Capacity)
          throw new InvalidOperationException("Invalid shared video frame dimensions");
        uint shared=(uint)Json.Number(frame,"texture",0);
        if(shared!=0)return Upload(width,height,shared);
        if(texture!=null && !gpu)Detach();
        if(gpu) {
          try {return Upload(width,height);}
          catch(Exception error) {gpu=false;Detach();Client.RecordDiagnostic("Video texture",error.Message);}
        }
        bool fresh=bitmap == null || bitmap.PixelWidth != width || bitmap.PixelHeight != height;
        if (fresh) bitmap = new WriteableBitmap(width,height,96,96,PixelFormats.Bgr32,null);
        if (fresh || !Json.Flag(frame,"unchanged"))
          bitmap.WritePixels(new Int32Rect(0,0,width,height),view.SafeMemoryMappedViewHandle.DangerousGetHandle(),width*height*4,width*4);
        return bitmap;
      }
      public void Dispose() { try {Detach();} finally {view.Dispose(); mapping.Dispose();} }
    }
    internal static void TestTexture(Window owner) {
      using(var surface=new VideoSurface(new WindowInteropHelper(owner).Handle))
      using(var mapping=MemoryMappedFile.OpenExisting(surface.Name))
      using(var input=mapping.CreateViewAccessor()){
        int color=0x123456;
        foreach(int width in new[]{320,320,240}){
          color^=0xffffff;
          input.Write(0,color);
          var frame=new Dictionary<string,object>{{"width",width},{"height",560-width}};
          var picture=surface.Present(frame);
          if(!(picture is D3DImage) || FrameWidth(picture)!=width || FrameHeight(picture)!=560-width)
            throw new InvalidOperationException("GPU surface self-test failed");
          ((VideoTexture)picture).VerifyPixel(color);
        }
      }
    }
    async Task Frames() {
      VideoSurface surface = null;
      try { surface = new VideoSurface(new WindowInteropHelper(this).Handle); } catch (Exception ex) { Client.RecordDiagnostic("Remote video surface",ex.Message); }
      using (surface) await Frames(surface);
    }
    async Task Frames(VideoSurface surface) {
      bool streaming = false, legacy = false, jpegOnly = false, h264Only = false;
      bool useSurface = surface != null;
      int revision = streamRevision;
      while (!closed) {
        if(restarting) { await Task.Delay(100); continue; }
        if(revision!=streamRevision) {
          revision=streamRevision;
          streaming=legacy=jpegOnly=h264Only=false;
        }
        var ended=Json.Get(main.State,"controlEnded"); if(Json.Text(ended,"id")==device.Id && Json.Number(ended,"at",0)>=openedAt) { main.NotifyInfo(string.IsNullOrEmpty(Json.Text(ended,"message"))?Locale.T("对方已结束控制"):Json.Text(ended,"message")); Close(); break; }
        if(controlling && (DateTime.UtcNow-acquiredAt).TotalSeconds>2 && Json.Text(main.State,"active") != device.Id) controlling=false;
        await BeginControl(); if(closed)break;
        if (restarting || conflict || !prepared || (wantsControl && !controlling)) { await Task.Delay(500); continue; }
        bool retry = false, mediaOnly = false;int version=sessionVersion;
        try {
          if (!legacy && !streaming) { var opened=await main.Client.Call("stream-open", new { id = device.Id, jpegOnly = jpegOnly, surface = useSurface ? surface.Name : null, audio = true, localCursor = MacTarget && controlling }); h264Only=Json.Flag(opened,"h264Only"); streaming = true; }
          if (closed) { await main.Client.Call("stream-close", new { id = device.Id }); break; }
          if(version!=sessionVersion)continue;
          // Leave the dispatcher available for native move/resize messages
          // before requesting the next shared frame. Audio runs independently.
          if(moving){
            if(!dragging)await Task.Delay(32);
            await System.Windows.Threading.Dispatcher.Yield(System.Windows.Threading.DispatcherPriority.Background);
            if(closed||version!=sessionVersion)continue;
          }
          var frame = await main.Client.Call(streaming ? "stream-next" : "screen", new { id = device.Id });
          if(closed)break;if(version!=sessionVersion)continue;
          ImageSource bitmap;
          if (Json.Flag(frame,"surface")) {
            try { bitmap = surface.Present(frame); }
            catch (Exception ex) { throw new Exception("VIDEO_SURFACE_FAILED: " + ex.Message,ex); }
          } else {
            bitmap = Json.Flag(frame,"unchanged") ? image.Source :
              await Task.Run(() => MainWindow.DecodeImage(Json.Text(frame, "data")));
          }
          if (!closed && version==sessionVersion) {
            if(!Json.Flag(frame,"unchanged") || image.Source!=bitmap){image.Source = bitmap;picturePending=bitmap!=null;}
            UpdateMacCursor(frame);
            if (!dragging && bitmap != null) {
              int pw=FrameWidth(bitmap),ph=FrameHeight(bitmap);
              bool ratioChanged=Math.Abs(screenRatio-(double)pw/ph)>.0001;
              if(!fitted || ratioChanged){fitted=true; UpdateLayout();if(!restoredGeometry || ratioChanged)FitScreen(pw,ph);}
            }
            modeStat.Text=controlling?Locale.T("正在控制"):Locale.T("仅查看");codecStat.Text=streaming?(Json.Text(frame,"codec")=="h264"?"H.264":"JPEG"):Locale.T("截图");bitrateStat.Text=Json.Get(frame,"bitrate")==null?"-- Mbps":(Json.Number(frame,"bitrate",0)/1000000).ToString("0.0")+" Mbps";
            status.Text = modeStat.Text+" · "+codecStat.Text+" · "+fpsStat.Text+" · "+bitrateStat.Text;
            if(Json.Text(frame,"audioStatus")=="permission-required")status.Text+=" · "+Locale.T("请在被控设备授权共享系统声音");
            status.ToolTip = status.Text + " · " + (Json.Number(frame,"bitrate",4000000)/1000000).ToString("0.0") + " Mbps";
            if(inputFailure!=null && !controlling) {status.Text=inputFailure;status.ToolTip=inputFailure;}
          }
          if (legacy) await Task.Delay(50);
        }
        catch (Exception ex) {
          Client.RecordDiagnostic("Remote video", ex.ToString());
          if(closed)break;if(version!=sessionVersion)continue;
          status.Text = MainWindow.DisplayError(ex.Message);
          if(ex.Message.StartsWith("CONTROL_ENDED:")) { main.NotifyInfo(Locale.T("对方已结束控制")); Close(); break; }
          if(useSurface && ex.Message.StartsWith("VIDEO_SURFACE_FAILED:")) {
            useSurface=false;
            mediaOnly=retry=true;
          } else if(ex.Message.StartsWith("VIDEO_STALLED:")) {
            status.Text=Locale.T("正在重新连接");
            mediaOnly=retry=true;
          } else {
            controlling=false; if(wantsControl) prepared=false;
            if(Terminal(ex.Message)) { conflict = true; wantsControl = false; }
            if (ex.Message.StartsWith("VIDEO_H264_REQUIRED:") || ex.Message.Contains("Root 投屏需要 H.264")) { h264Only=true; jpegOnly=false;legacy=false; }
            else if (!h264Only && (ex.Message.Contains("不支持") || ex.Message.Contains("接口不存在"))) legacy = true;
            else if (!h264Only && (ex.Message.Contains("解码") || ex.Message.Contains("视频帧"))) jpegOnly = true;
            retry = true;
          }
        }
        if (retry) {
          if (streaming || legacy) {
            try { await main.Client.Call("stream-close", new { id = device.Id }); } catch { }
            streaming = false;
          }
          if(mediaOnly)continue;
          if (!closed && version==sessionVersion && (wantsControl || conflict)) {
            freshRequest=true;
            await ReleaseInput();
          }
          await Task.Delay(1500);
        }
      }
    }
    Task Release() { var previous=releaseTask;releaseTask=ReleaseAfter(previous);return releaseTask; }
    async Task ReleaseAfter(Task previous) {
      try{await previous;}catch{}
      resumeOnActivate=false;
      wantsControl=false;fallbackAccepted=false;sessionVersion++;
      inputFailure=null;
      await ReleaseInput();
    }
    async Task ReleaseInput() {
      controlling=false;pendingMove=null;forwardedKeys.Clear();heldButtons.Clear();image.ReleaseMouseCapture();
      try { await inputs; await main.Client.Call("release", new {id=device.Id}); } catch { }
    }
    async Task Send(object input) {
      if (closed || !controlling || input == null) return;
      int version=sessionVersion;var before = inputs; var completion = new TaskCompletionSource<object>(); inputs = completion.Task; Task recovery=Task.FromResult(0);
      try { await before; if (!closed && controlling && version==sessionVersion) await main.Client.Call("input", new { id = device.Id, input = input }); }
      catch (Exception ex) { if(!closed && version==sessionVersion){controlling = false; prepared=false; pendingMove=null; image.ReleaseMouseCapture(); if(Terminal(ex.Message)) {wantsControl=false;conflict=true;} inputFailure=MainWindow.DisplayError(ex.Message); status.Text=inputFailure;status.ToolTip=inputFailure; recovery=main.Client.Call("release", new {id=device.Id}).ContinueWith(t => { });} }
      await recovery; completion.TrySetResult(null);
    }
    async Task SendButton(object position, int button, bool down) { pendingMove=null;var moved=Send(position);await Send(new {kind="button",button=button,down=down});await moved; }
    async void FlushMove() { if (moveBusy) return; moveBusy = true; try { while (pendingMove != null && controlling) { var next = pendingMove; pendingMove = null; await Send(next); } } finally { moveBusy = false; } }
    void TextDialog() {
      if (!controlling) { status.Text = Locale.T("请先开始控制"); return; }
      var panel = MainWindow.Column(); var box = MainWindow.Field(panel, "发送到目标应用的文本", ""); box.AcceptsReturn = true; box.Height = 120;
      var dialog = new Window { Title = Locale.T("输入文本"), Width = 480, SizeToContent = SizeToContent.Height, Owner = this, Resources = Resources, FontFamily = FontFamily, WindowStartupLocation = WindowStartupLocation.CenterOwner, }; WindowShell.Wrap(dialog, panel, false);
      var failure=MainWindow.Text("",12,"#C04A5C");failure.TextWrapping=TextWrapping.Wrap;failure.Margin=new Thickness(0,12,0,12);panel.Children.Add(failure);
      var send=MainWindow.LButton("发送",delegate{});panel.Children.Add(send);
      send.Click+=async delegate { if(!send.IsEnabled)return;send.IsEnabled=false;box.IsEnabled=false;failure.Text=Locale.T("正在发送…"); try { if (!controlling || !wantsControl || conflict) throw new Exception(Locale.T("控制已停止，请关闭文字窗口后重新开始控制")); await main.Client.Call("text", new { id = device.Id, text = box.Text }); dialog.Close(); image.Focus(); } catch(Exception ex) { failure.Text=MainWindow.DisplayError(ex.Message); } finally {send.IsEnabled=true;box.IsEnabled=true;} };
      showingModeDialog = true; try { dialog.ShowDialog(); } finally { showingModeDialog = false; }
    }
    public static string KeyCode(Key key) {
      if (key >= Key.A && key <= Key.Z) return "Key" + key;
      if (key >= Key.D0 && key <= Key.D9) return "Digit" + ((int)key - (int)Key.D0);
      if (key >= Key.NumPad0 && key <= Key.NumPad9) return "Numpad" + ((int)key - (int)Key.NumPad0);
      if (key >= Key.F1 && key <= Key.F12) return key.ToString();
      var names = new Dictionary<Key, string> { { Key.LeftCtrl, "ControlLeft" }, { Key.RightCtrl, "ControlRight" }, { Key.LeftShift, "ShiftLeft" }, { Key.RightShift, "ShiftRight" }, { Key.LeftAlt, "AltLeft" }, { Key.RightAlt, "AltRight" }, { Key.LWin, "MetaLeft" }, { Key.RWin, "MetaRight" }, { Key.Left, "ArrowLeft" }, { Key.Right, "ArrowRight" }, { Key.Up, "ArrowUp" }, { Key.Down, "ArrowDown" }, { Key.Back, "Backspace" }, { Key.Return, "Enter" }, { Key.Escape, "Escape" }, { Key.Tab, "Tab" }, { Key.Space, "Space" }, { Key.Delete, "Delete" }, { Key.Insert, "Insert" }, { Key.Home, "Home" }, { Key.End, "End" }, { Key.PageUp, "PageUp" }, { Key.PageDown, "PageDown" }, { Key.CapsLock, "CapsLock" }, { Key.Oem1, "Semicolon" }, { Key.OemPlus, "Equal" }, { Key.OemComma, "Comma" }, { Key.OemMinus, "Minus" }, { Key.OemPeriod, "Period" }, { Key.Oem2, "Slash" }, { Key.Oem3, "Backquote" }, { Key.Oem4, "BracketLeft" }, { Key.Oem5, "Backslash" }, { Key.Oem6, "BracketRight" }, { Key.Oem7, "Quote" } };
      string value; return names.TryGetValue(key, out value) ? value : null;
    }
  }
}
