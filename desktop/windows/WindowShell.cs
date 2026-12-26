using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Shell;
using System.Windows.Media.Effects;
using System.Windows.Threading;

namespace LanLink.Desktop {
  // A shared native window frame keeps the main window, dialogs and remote view consistent.
  public static class WindowShell {
    // Blur only the application surface behind a popup; never blur its foreground labels.
    // The popup lives in another HWND, so sampling the owner does not recurse into itself.
    public static void GlassMenu(ContextMenu menu, Window owner) {
      Action update = delegate {
        var source = owner.Content as FrameworkElement;
        var root = menu.Template.FindName("GlassRoot", menu) as Grid;
        var sample = menu.Template.FindName("GlassSample", menu) as Rectangle;
        var tint = menu.Template.FindName("GlassTint", menu) as Border;
        if (source == null || root == null || sample == null || tint == null || root.ActualWidth <= 0 || root.ActualHeight <= 0) return;
        root.Clip = new RectangleGeometry(new Rect(0, 0, root.ActualWidth, root.ActualHeight), 16, 16);
        if (SystemParameters.HighContrast) { sample.Fill = null; tint.Background = MainWindow.Brush("#FFFFFF"); return; }
        Point origin = source.PointFromScreen(root.PointToScreen(new Point(0, 0)));
        sample.Fill = new VisualBrush(source) { ViewboxUnits = BrushMappingMode.Absolute, Viewbox = new Rect(origin.X, origin.Y, root.ActualWidth, root.ActualHeight), Stretch = Stretch.Fill, AlignmentX = AlignmentX.Left, AlignmentY = AlignmentY.Top };
        sample.Effect = new BlurEffect { KernelType = KernelType.Gaussian, Radius = 28, RenderingBias = RenderingBias.Performance };
        tint.Background = MainWindow.Brush("#9EF8FAFF");
      };
      menu.Opened += delegate { menu.Dispatcher.BeginInvoke(update, DispatcherPriority.Loaded); };
      menu.SizeChanged += delegate { if (menu.IsOpen) menu.Dispatcher.BeginInvoke(update, DispatcherPriority.Loaded); };
      menu.Closed += delegate { var sample = menu.Template.FindName("GlassSample", menu) as Rectangle; if (sample != null) sample.Fill = null; };
    }
    public static FrameworkElement Glyph(string name, double size = 20) {
      string geometry;
      switch (name) {
        case "brand": geometry = "M4,3 L14,3 Q16,3 16,5 L16,15 L6,15 Q4,15 4,13 Z M9,9 L20,9 L20,21 L9,21 Z"; break;
        case "play": geometry = "M7,4 L20,12 L7,20 Z"; break;
        case "stop": geometry = "M6,6 L18,6 L18,18 L6,18 Z"; break;
        case "quality": geometry = "M3,3 L3,21 L22,21 M6,17 L11,10 L15,13 L21,5"; break;
        case "tools": geometry = "M21 5.5 L16.5 10 L14 9.5 L13.5 7 L18 2.5 A6.5 6.5 0 0 0 9.6 10.7 L3 17.3 A2.6 2.6 0 0 0 6.7 21 L13.3 14.4 A6.5 6.5 0 0 0 21 5.5 Z"; break;
        case "settings": geometry = "M9,3 L15,3 L16,6 L19,7 L21,10 L19,13 L19,17 L16,19 L13,19 L10,21 L7,19 L6,16 L3,14 L3,10 L6,8 L7,5 Z M16,12 A4,4 0 1 1 8,12 A4,4 0 1 1 16,12"; break;
        case "account": geometry = "M16,7 A4,4 0 1 1 8,7 A4,4 0 1 1 16,7 M4,21 L4,19 C4,12 20,12 20,19 L20,21"; break;
        case "permissions": geometry = "M12,2 L21,6 L20,14 Q18,20 12,23 Q6,20 4,14 L3,6 Z M7,12 L11,16 L17,9"; break;
        case "adb": geometry = "M8,3 L16,3 L16,18 L8,18 Z M10,21 L14,21 M12,18 L12,21 M10,6 L14,6"; break;
        case "upload": geometry="M4,16 L4,21 L20,21 L20,16 M12,16 L12,3 M7,8 L12,3 L17,8"; break;
        case "download": geometry="M4,16 L4,21 L20,21 L20,16 M12,3 L12,16 M7,11 L12,16 L17,11"; break;
        case "refresh": geometry="M20,9 A8,8 0 1 0 20,15 M20,4 L20,9 L15,9"; break;
        case "clipboard-upload": geometry="M8,5 L5,5 Q3,5 3,7 L3,20 Q3,22 5,22 L14,22 Q16,22 16,20 L16,18 M7,2 L12,2 Q13,2 13,3 L13,6 L6,6 L6,3 Q6,2 7,2 M6,11 L11,11 M6,15 L10,15 M19,15 L19,4 M15,8 L19,4 L23,8";break;
        case "clipboard-download": geometry="M8,5 L5,5 Q3,5 3,7 L3,20 Q3,22 5,22 L14,22 Q16,22 16,20 L16,18 M7,2 L12,2 Q13,2 13,3 L13,6 L6,6 L6,3 Q6,2 7,2 M6,11 L11,11 M6,15 L10,15 M19,4 L19,15 M15,11 L19,15 L23,11";break;
        case "audio-mic": geometry="M9,5 A3,3 0 0 1 15,5 L15,12 A3,3 0 0 1 9,12 Z M5,10 L5,12 A7,7 0 0 0 19,12 L19,10 M12,19 L12,22 M9,22 L15,22";break;
        case "audio-out": geometry="M3,9 L7,9 L12,4 L12,20 L7,15 L3,15 Z M16,8 Q20,12 16,16 M19,5 Q25,12 19,19";break;
        case "wave": geometry="M2,10 L2,14 M6,6 L6,18 M10,3 L10,21 M14,7 L14,17 M18,5 L18,19 M22,10 L22,14"; break;
        case "clipboard": geometry="M8,6 L5,6 L5,21 L19,21 L19,6 L16,6 M9,3 L15,3 L15,8 L9,8 Z M8,12 L16,12 M8,16 L14,16"; break;
        case "plus": geometry = "M12,5 L12,19 M5,12 L19,12"; break;
        case "close": geometry = "M6,6 L18,18 M6,18 L18,6"; break;
        case "minimize": geometry = "M5,12 L19,12"; break;
        case "maximize": geometry = "M6,6 L18,6 L18,18 L6,18 Z"; break;
        case "sidebar": geometry = "M4,5 L20,5 L20,19 L4,19 Z M15,5 L15,19"; break;
        case "collapse-left": geometry = "M15,6 L9,12 L15,18"; break;
        case "arrow-right": geometry = "M3,12 L21,12 M15,6 L21,12 L15,18"; break;
        case "expand-right": geometry = "M9,6 L15,12 L9,18"; break;
        case "return": geometry = "M9,7 L4,12 L9,17 M4,12 L15,12 C22,12 22,20 15,20"; break;
        case "files": geometry="M3,7 L3,4 L10,4 L13,7 L21,7 L21,21 L3,21 Z M3,9 L21,9";break;
        case "file": geometry = "M6,3 L14,3 L19,8 L19,21 L6,21 Z M14,3 L14,8 L19,8"; break;
        case "paste": geometry = "M8,6 L5,6 L5,21 L19,21 L19,6 L16,6 M9,3 L15,3 L15,8 L9,8 Z"; break;
        case "power": geometry = "M12,2 L12,12 M7,5 A8,8 0 1 0 17,5"; break;
        case "lock": geometry = "M7,10 L7,7 C7,1 17,1 17,7 L17,10 M6,10 L18,10 Q20,10 20,12 L20,20 Q20,22 18,22 L6,22 Q4,22 4,20 L4,12 Q4,10 6,10 Z M12,15 L12,17"; break;
        case "layout": geometry = "M3,4 L10,4 L10,11 L3,11 Z M14,4 L21,4 L21,11 L14,11 Z M3,15 L10,15 L10,22 L3,22 Z M14,15 L21,15 L21,22 L14,22 Z"; break;
        case "display": geometry = "M2,4 H22 V17 H2 Z M12,17 V21 M7,21 H17"; break;
        case "pointer": geometry = "M6,3 L6,20 L11,15 L15,21 L18,19 L14,13 L21,12 Z"; break;
        case "keyboard": geometry = "M2,6 L22,6 L22,19 L2,19 Z M5,9 L6,9 M9,9 L10,9 M13,9 L14,9 M17,9 L19,9 M5,12 L6,12 M9,12 L10,12 M13,12 L14,12 M17,12 L19,12 M7,16 L17,16"; break;
        case "wifi": geometry = "M2,8 Q12,0 22,8 M5,12 Q12,6 19,12 M8,16 Q12,12 16,16 M11,20 L13,20"; break;
        case "bluetooth": geometry = "M5,5 L19,17 L12,22 L12,2 L19,7 L5,19"; break;
        default: geometry = "M3,4 L21,4 L21,17 L3,17 Z M12,17 L12,21 M7,21 L17,21"; break;
      }
      return new Viewbox { Width = size, Height = size, Child = new System.Windows.Shapes.Path { Data = Geometry.Parse(geometry), Stroke = MainWindow.Brush(name=="clipboard-upload"||name=="clipboard-download"||name=="plus"?"#5B6BD5":"#65748B"), StrokeThickness = 1.55, StrokeLineJoin = PenLineJoin.Round, StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, Width = 24, Height = 24 } };
    }
    // Recolors glyphs and labels inside a button that uses the solid "Primary" style.
    public static T OnAccent<T>(T content) where T : class {
      var path = content as System.Windows.Shapes.Path; if (path != null) path.Stroke = MainWindow.Brush("#FFFFFF");
      var text = content as TextBlock; if (text != null) text.Foreground = MainWindow.Brush("#FFFFFF");
      var panel = content as Panel; if (panel != null) foreach (UIElement child in panel.Children) OnAccent<object>(child);
      var decorator = content as Decorator; if (decorator != null) OnAccent<object>(decorator.Child);
      return content;
    }
    public static FrameworkElement DisclosureArrow(){
      var svg=new System.Xml.XmlDocument{XmlResolver=null};
      svg.Load(System.IO.Path.Combine(MainWindow.Root,"src/assets/sidebar-chevron.svg"));
      var path=(System.Xml.XmlElement)svg.GetElementsByTagName("path")[0];
      return new Path{Data=Geometry.Parse(path.GetAttribute("d")),Width=16,Height=16,StrokeThickness=1.6,
        Stroke=MainWindow.Brush("#65748B"),StrokeLineJoin=PenLineJoin.Round,StrokeStartLineCap=PenLineCap.Round,
        StrokeEndLineCap=PenLineCap.Round,RenderTransformOrigin=new Point(.5,.5),VerticalAlignment=VerticalAlignment.Center};
    }
    public static object Label(string text, string icon) {
      var row = new StackPanel { Orientation = Orientation.Horizontal };
      var glyph = Glyph(icon); glyph.Margin = new Thickness(0, 0, 12, 0); row.Children.Add(glyph);
      var label=MainWindow.LText(text, 13);label.MaxWidth=104;row.Children.Add(label); return row;
    }
    public static Button CaptionButton(string icon,string tip,Action action,bool dark=false) {
      var button=MainWindow.Button("",action);button.Content=Glyph(icon,18);button.Width=36;button.Height=32;button.Padding=new Thickness(0);button.Margin=new Thickness(2,0,2,0);button.Background=Brushes.Transparent;button.BorderThickness=new Thickness(0);UiLocale.Bind(button,FrameworkElement.ToolTipProperty,tip);
      if(dark)((System.Windows.Shapes.Path)((Viewbox)button.Content).Child).Stroke=new SolidColorBrush(Color.FromRgb(199,205,216));
      UiLocale.Bind(button,System.Windows.Automation.AutomationProperties.NameProperty,tip);return button;
    }
    public static Border Wrap(Window window, UIElement content, bool resize = true, bool compact = false, bool dark = false, UIElement captionAccessory = null, Action<FrameworkElement> captionReady = null, bool edgeCaption=false, Action toggleZoom=null, Action beginDrag=null) {
      window.WindowStyle = WindowStyle.None;
      window.ResizeMode = resize ? ResizeMode.CanResize : ResizeMode.NoResize;
      window.Background = dark ? Brushes.Black : MainWindow.Brush("#EFF3FA");
      window.UseLayoutRounding = true; window.SnapsToDevicePixels = true;
      TextOptions.SetTextFormattingMode(window, TextFormattingMode.Display);
      WindowChrome.SetWindowChrome(window, new WindowChrome { CaptionHeight = 0, ResizeBorderThickness = new Thickness(resize ? 6 : 0), GlassFrameThickness = new Thickness(0), CornerRadius = new CornerRadius(20), UseAeroCaptionButtons = false });
      var frame = new Border { CornerRadius = new CornerRadius(20), BorderThickness = new Thickness(1), BorderBrush = dark ? Brushes.Black : MainWindow.Brush("#DFE5EF"), Background = dark ? Brushes.Black : MainWindow.Brush("#F1F5FB") };
      var root = new Grid(); root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(compact ? 38 : 52) }); root.RowDefinitions.Add(new RowDefinition()); frame.Child = root;
      var caption = new Grid { Background = Brushes.Transparent, Margin = new Thickness(18, 0, 10, 0) };
      caption.ColumnDefinitions.Add(new ColumnDefinition()); caption.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); root.Children.Add(caption);
      var label = new DockPanel { VerticalAlignment = VerticalAlignment.Center };
      if (!compact) { var brand = Glyph("brand", 23); brand.Margin = new Thickness(0, 0, 10, 0); DockPanel.SetDock(brand, Dock.Left); label.Children.Add(brand); } var captionText=MainWindow.Text(window.Title, compact ? 12 : 14,dark?"#DCE0E8":"#202C43");if(dark)captionText.Foreground=new SolidColorBrush(Color.FromRgb(220,224,232));captionText.SetBinding(TextBlock.TextProperty,new System.Windows.Data.Binding("Title"){Source=window});captionText.TextTrimming=TextTrimming.CharacterEllipsis;label.Children.Add(captionText); caption.Children.Add(label);
      if(toggleZoom==null)toggleZoom=()=>window.WindowState=window.WindowState==WindowState.Maximized?WindowState.Normal:WindowState.Maximized;
      caption.MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e) {
        if (e.ClickCount == 2 && resize) toggleZoom();
        else if (e.LeftButton == MouseButtonState.Pressed) { if(beginDrag!=null)beginDrag();else window.DragMove(); }
      };
      caption.MouseRightButtonUp += delegate(object sender, MouseButtonEventArgs e) { SystemCommands.ShowSystemMenu(window, window.PointToScreen(e.GetPosition(window))); };
      var controls = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center }; Grid.SetColumn(controls, 1); caption.Children.Add(controls);
      if(captionAccessory!=null)controls.Children.Add(captionAccessory);
      Action<string, string, Action> add = (icon, tip, action) => {
        controls.Children.Add(CaptionButton(icon,tip,action,dark));
      };
      if (resize) { add("minimize", "最小化", () => window.WindowState = WindowState.Minimized); add("maximize", "最大化 / 还原", toggleZoom); }
      add("close", "关闭", window.Close);
      if(captionReady!=null)captionReady(caption);
      if(edgeCaption){
        root.RowDefinitions[0].Height=new GridLength(0);
        caption.ClipToBounds=true;
        caption.Background=Brushes.Black;
        caption.Margin=new Thickness(0);
        label.Margin=new Thickness(12,0,0,0);controls.Margin=new Thickness(0,0,6,0);
      }
      Grid.SetRow(content,1);root.Children.Add(content);
      frame.SizeChanged += delegate { frame.Clip = new RectangleGeometry(new Rect(0, 0, frame.ActualWidth, frame.ActualHeight), window.WindowState == WindowState.Maximized ? 0 : 20, window.WindowState == WindowState.Maximized ? 0 : 20); };
      window.StateChanged += delegate {
        // RemoteWindow reserves the frame margins for its slide-out bars, even after restore.
        if (!edgeCaption) frame.Margin = new Thickness(window.WindowState == WindowState.Maximized ? 7 : 0);
        frame.CornerRadius = new CornerRadius(window.WindowState == WindowState.Maximized ? 0 : 20);
      };
      window.Content = frame; return frame;
    }
  }
}
