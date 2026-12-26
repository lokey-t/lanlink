using System;
using System.Collections;
using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Threading;

namespace LanLink.Desktop {
  // Bluetooth-only devices, the offline shelf and canvas panning for the device page.
  public partial class MainWindow {
    CheckBox settingsGameMode;
    bool layoutPanning; Point layoutPanStart; double layoutPanHorizontal, layoutPanVertical;
    Window offlineWindow, externalAddWindow; Action offlineRender;

    // Dragging empty canvas moves the viewport; device cards keep their own drag.
    void EnableLayoutPanning() {
      canvas.MouseLeftButtonDown += delegate(object sender, MouseButtonEventArgs e) {
        if (e.OriginalSource != canvas || layoutScroll == null) return;
        layoutPanning = true; layoutPanStart = e.GetPosition(layoutScroll);
        layoutPanHorizontal = layoutScroll.HorizontalOffset; layoutPanVertical = layoutScroll.VerticalOffset;
        canvas.CaptureMouse(); canvas.Cursor = Cursors.SizeAll; e.Handled = true;
      };
      canvas.MouseMove += delegate(object sender, MouseEventArgs e) {
        if (!layoutPanning) return;
        var point = e.GetPosition(layoutScroll);
        layoutScroll.ScrollToHorizontalOffset(layoutPanHorizontal - (point.X - layoutPanStart.X));
        layoutScroll.ScrollToVerticalOffset(layoutPanVertical - (point.Y - layoutPanStart.Y));
      };
      canvas.MouseLeftButtonUp += delegate { if (layoutPanning) canvas.ReleaseMouseCapture(); };
      canvas.LostMouseCapture += delegate { layoutPanning = false; canvas.Cursor = null; };
    }

    object ExternalInfo(string id) {
      var list = Json.Get(State, "externalDevices") as IEnumerable;
      return list == null ? null : list.Cast<object>().FirstOrDefault(item => Json.Text(item, "id") == id);
    }
    void ApplyExternal(Device d) {
      var info = ExternalInfo(d.Id);
      d.LastOnline = Json.Number(info, "lastOnline", 0);
      d.External = true; d.HostId = Json.Text(info, "host"); d.HostName = Json.Text(info, "hostName");
      d.HostOnline = Json.Flag(info, "hostOnline"); d.Online = Json.Flag(info, "online");
    }
    // Names the group computer whose Bluetooth the device is paired with.
    string ExternalStatus(Device d) {
      if (Json.Text(State, "active") == d.Id) return Locale.T("● 正在控制") + " · " + d.HostName;
      if (d.Online) return Locale.T("蓝牙已连接 · ") + d.HostName;
      return d.HostOnline ? Locale.T("蓝牙未连接 · ") + d.HostName : d.HostName + Locale.T(" 不在线");
    }
    MenuItem ExternalControlAction(Device d) {
      var item = Menu(Locale.T("切换键鼠到此设备"), async () => { await Client.Call("control", new { id = d.Id, capture = true, newSession = true }); await Refresh(); }, d.Online);
      if (!d.Online) { item.ToolTip = ExternalStatus(d); ToolTipService.SetShowOnDisabled(item, true); }
      return item;
    }
    async Task RemoveExternal(Device d, Window owner) {
      if (!Confirm(owner, Locale.T("移除蓝牙设备"), Locale.T("将「") + d.Name + Locale.T("」从本组移除？移除后可在该设备的蓝牙设置中忽略这台电脑。"))) return;
      await Client.Call("external-remove", new { id = d.Id });
      signature = ""; await Refresh(); Toast(Locale.T("蓝牙设备已移除"), 3);
    }
    // Other computers keep the Bluetooth links they paired; say so before the master moves.
    bool ConfirmMasterSwitch(string id) {
      var list = Json.Get(State, "externalDevices") as IEnumerable;
      if (list == null || id == MasterId) return true;
      var hosts = list.Cast<object>().Where(item => Json.Text(item, "host") != id).Select(item => Json.Text(item, "hostName")).Distinct().ToArray();
      if (hosts.Length == 0) return true;
      return Confirm(this, Locale.T("切换主设备"), Locale.T("已有蓝牙设备连接在「") + string.Join("、", hosts) + Locale.T("」的蓝牙上。切换主设备后，它们仍连接在原来的电脑，新的主设备会通过局域网经由那台电脑控制它们；那台电脑不在线时将无法操控这些蓝牙设备。确定切换主设备吗？"));
    }

    Border OfflineDevicesTile(int count) {
      var panel = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
      var icon = WindowShell.Glyph("devices", 26); icon.Margin = new Thickness(0, 0, 14, 0); icon.Opacity = .7; panel.Children.Add(icon);
      var words = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
      var name = LText("不在线设备", 14); name.FontWeight = FontWeights.SemiBold; words.Children.Add(name);
      var detail = Text(count + Locale.T(" 台 · 点击管理"), 12, "#65748B"); detail.Margin = new Thickness(0, 6, 0, 0); words.Children.Add(detail);
      panel.Children.Add(words);
      var arrow = Text("›", 18, "#65748B"); arrow.Margin = new Thickness(14, 0, 0, 0); panel.Children.Add(arrow);
      var border = new Border { Child = panel, Width = 212, Height = 78, CornerRadius = new CornerRadius(18), BorderThickness = new Thickness(1), BorderBrush = Brush("#DFE5EF"), Background = Brush("#F9FBFE"), Padding = new Thickness(18), Margin = new Thickness(0, 0, 10, 0), Cursor = Cursors.Hand, Focusable = true, ToolTip = Locale.T("查看并管理不在线的设备") };
      System.Windows.Automation.AutomationProperties.SetAutomationId(border, "offlineDevices");
      System.Windows.Automation.AutomationProperties.SetName(border, Locale.T("不在线设备") + " " + count);
      border.MouseLeftButtonUp += delegate { OpenOfflineDevices(); };
      border.KeyDown += delegate(object sender, KeyEventArgs e) { if (e.Key == Key.Enter || e.Key == Key.Space) { OpenOfflineDevices(); e.Handled = true; } };
      return border;
    }
    void OpenOfflineDevices() {
      if (offlineWindow != null) { offlineWindow.Activate(); return; }
      var panel = Column(); var window = Dialog(Locale.T("不在线设备"), panel, 540); offlineWindow = window;
      Action render = null;
      render = () => {
        panel.Children.Clear();
        var heading = LText("不在线设备", 22); heading.Margin = new Thickness(0, 0, 0, 8); panel.Children.Add(heading);
        var hint = LText("不在线的设备收纳在这里，重新上线后会自动回到设备列表。", 13, "#65748B"); hint.Margin = new Thickness(0, 0, 0, 16); panel.Children.Add(hint);
        var positions = LayoutCells();
        var offline = devices.Where(d => !d.Local && !d.Online).OrderByDescending(d => d.LastOnline).ThenBy(d => d.Name).ThenBy(d => d.Id).ToList();
        if (offline.Count == 0) { var empty = LText("当前没有不在线的设备", 14, "#65748B"); empty.Margin = new Thickness(0, 12, 0, 20); panel.Children.Add(empty); }
        foreach (var item in offline) {
          var d = item; bool placed = positions.ContainsKey(d.Id);
          var row = new Grid(); row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); row.ColumnDefinitions.Add(new ColumnDefinition()); row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
          var icon = new Border { Width = 38, Height = 38, CornerRadius = new CornerRadius(10), Background = Brush("#ECEEFC"), Margin = new Thickness(0, 0, 12, 0), Child = DeviceGlyph(d, 20), VerticalAlignment = VerticalAlignment.Center }; row.Children.Add(icon);
          var words = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
          var name = Text(d.Name, 14); name.FontWeight = FontWeights.SemiBold; words.Children.Add(name);
          var state = Text(DeviceType(d) + " · " + (d.External ? ExternalStatus(d) : Locale.T("离线")) + (placed ? Locale.T(" · 已在布局中") : ""), 12, "#65748B"); state.Margin = new Thickness(0, 4, 0, 0); state.TextWrapping = TextWrapping.Wrap; state.TextTrimming = TextTrimming.None; words.Children.Add(state);
          var when = d.LastOnline > 0 && d.LastOnline < 253402214400000d
            ? new DateTime(1970,1,1,0,0,0,DateTimeKind.Utc).AddMilliseconds(d.LastOnline).ToLocalTime().ToString("yyyy-MM-dd HH:mm")
            : Locale.T("暂无记录");
          words.Children.Add(Text(Locale.T("上次在线") + " " + when, 12, "#65748B"));
          Grid.SetColumn(words, 1); row.Children.Add(words);
          var actions = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(12, 0, 0, 0) };
          if (placed) {
            var unplace = LButton("移出布局", () => Run(async () => { await Client.Call("layout-remove", new { id = d.Id }); signature = ""; await Refresh(); }));
            unplace.FontSize = 12; unplace.Padding = new Thickness(10, 6, 10, 6); unplace.Margin = new Thickness(0, 0, 8, 0); actions.Children.Add(unplace);
          }
          var remove = LButton(d.External ? "移除…" : "移出设备…", () => Run(async () => {
            if (d.External) { await RemoveExternal(d, window); return; }
            if (!Confirm(window, Locale.T("移出设备"), Locale.T("将 ") + d.Name + Locale.T(" 移出组？该设备需要重新配对，其他离线成员会保留身份。"))) return;
            await Client.Call("device-remove", new { id = d.Id }); signature = ""; await Refresh(); NotifyTransient(Locale.T("设备已移出组"));
          }));
          remove.FontSize = 12; remove.Padding = new Thickness(10, 6, 10, 6); remove.Foreground = Brush("#C04A5C"); actions.Children.Add(remove);
          Grid.SetColumn(actions, 2); row.Children.Add(actions);
          var card = new Border { Child = row, CornerRadius = new CornerRadius(12), Background = Brush("#FFFFFF"), BorderBrush = Brush("#DFE5EF"), BorderThickness = new Thickness(1), Padding = new Thickness(12), Margin = new Thickness(0, 0, 0, 8) };
          System.Windows.Automation.AutomationProperties.SetName(card, d.Name); panel.Children.Add(card);
        }
        var done = LButton("完成", () => window.Close()); done.Width = 104; done.HorizontalAlignment = HorizontalAlignment.Right; done.Margin = new Thickness(0, 10, 0, 0); panel.Children.Add(done);
      };
      offlineRender = render; window.Closed += delegate { offlineWindow = null; offlineRender = null; };
      render(); window.Show();
    }

    Border OtherDeviceCard() {
      var content = new StackPanel();
      var heading = new Grid(); heading.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(30) }); heading.ColumnDefinitions.Add(new ColumnDefinition());
      var glyph = WindowShell.Glyph("bluetooth", 20); glyph.HorizontalAlignment = HorizontalAlignment.Left; heading.Children.Add(glyph);
      var title = LText("其他设备", 17); title.FontWeight = FontWeights.SemiBold; Grid.SetColumn(title, 1); heading.Children.Add(title); content.Children.Add(heading);
      var hint = LText("没有安装 LanLink 的平板、手机或电脑，可以把主设备当作蓝牙键盘和鼠标连接。添加后会显示在设备列表和布局中。", 13, "#65748B"); hint.Margin = new Thickness(0, 8, 0, 14); content.Children.Add(hint);
      var add = LButton("添加其他设备", () => Run(OpenExternalAdd)); add.HorizontalAlignment = HorizontalAlignment.Left;
      System.Windows.Automation.AutomationProperties.SetAutomationId(add, "addOtherDevice"); content.Children.Add(add);
      return new Border { Child = content, Background = Brush("#FFFFFF"), BorderBrush = Brush("#DFE5EF"), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(16), Padding = new Thickness(20), Margin = new Thickness(0, 16, 0, 0), MaxWidth = 900, HorizontalAlignment = HorizontalAlignment.Stretch };
    }
    FrameworkElement GuideStep(int number, FrameworkElement body) {
      var row = new Grid { Margin = new Thickness(0, 0, 0, 12) }; row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); row.ColumnDefinitions.Add(new ColumnDefinition());
      var index = Text(number.ToString(), 12, "#5B6BD5"); index.FontWeight = FontWeights.SemiBold; index.HorizontalAlignment = HorizontalAlignment.Center;
      row.Children.Add(new Border { Width = 24, Height = 24, CornerRadius = new CornerRadius(12), Background = Brush("#ECEEFC"), Child = index, Margin = new Thickness(0, 0, 12, 0), VerticalAlignment = VerticalAlignment.Top });
      Grid.SetColumn(body, 1); row.Children.Add(body); return row;
    }
    // The device being added has no LanLink: the user pairs it with the master's
    // Bluetooth keyboard and mouse from that device's own system settings.
    async Task OpenExternalAdd() {
      if (externalAddWindow != null) { externalAddWindow.Activate(); return; }
      var started = await Client.Call("external-add-start");
      string requestId = Json.Text(started, "requestId"), bluetoothName = Json.Text(started, "name"), hostName = Json.Text(started, "hostName");
      bool local = Json.Flag(started, "local"), finished = false, checking = false, detected = false;
      var panel = Column(); var window = Dialog(Locale.T("添加其他设备"), panel, 540); externalAddWindow = window;
      var heading = LText("添加其他设备", 22); heading.Margin = new Thickness(0, 0, 0, 8); panel.Children.Add(heading);
      var intro = Text(local ? Locale.T("本机是主设备，已作为蓝牙键盘和鼠标等待连接。") : Locale.T("主设备「") + hostName + Locale.T("」已作为蓝牙键盘和鼠标等待连接。"), 13, "#65748B");
      intro.TextWrapping = TextWrapping.Wrap; intro.TextTrimming = TextTrimming.None; intro.Margin = new Thickness(0, 0, 0, 18); panel.Children.Add(intro);
      panel.Children.Add(GuideStep(1, LText("在要添加的设备上打开系统设置里的蓝牙。", 14)));
      var second = new StackPanel(); second.Children.Add(LText("在可连接的设备中选择下面这个名称并配对：", 14));
      var nameLabel = Text(bluetoothName, 18, "#5B6BD5"); nameLabel.FontWeight = FontWeights.SemiBold; nameLabel.TextWrapping = TextWrapping.Wrap; nameLabel.TextTrimming = TextTrimming.None;
      var nameRow = new StackPanel { Orientation = Orientation.Horizontal }; var bluetooth = WindowShell.Glyph("bluetooth", 18); bluetooth.Margin = new Thickness(0, 0, 10, 0); nameRow.Children.Add(bluetooth); nameRow.Children.Add(nameLabel);
      second.Children.Add(new Border { Child = nameRow, Background = Brush("#ECEEFC"), CornerRadius = new CornerRadius(10), Padding = new Thickness(14, 10, 14, 10), Margin = new Thickness(0, 8, 0, 0), HorizontalAlignment = HorizontalAlignment.Left });
      System.Windows.Automation.AutomationProperties.SetAutomationId(nameLabel, "externalBluetoothName");
      panel.Children.Add(GuideStep(2, second));
      panel.Children.Add(GuideStep(3, LText("如果主设备或该设备弹出配对请求，请在两边都选择允许。", 14)));
      var fourth = new StackPanel(); fourth.Children.Add(LText("连接成功后给它起个名字，再点击完成添加。", 14));
      var name = new TextBox { MaxLength = 40, Text = Locale.T("蓝牙设备"), Margin = new Thickness(0, 8, 0, 0), MinWidth = 260, HorizontalAlignment = HorizontalAlignment.Left };
      System.Windows.Automation.AutomationProperties.SetName(name, Locale.T("蓝牙设备名称")); fourth.Children.Add(name);
      panel.Children.Add(GuideStep(4, fourth));
      var dot = new Ellipse { Width = 8, Height = 8, Fill = Brush("#9A6E1F"), Margin = new Thickness(0, 0, 8, 0), VerticalAlignment = VerticalAlignment.Center };
      var status = Text(Locale.T("正在等待设备连接…"), 13, "#9A6E1F"); status.TextWrapping = TextWrapping.Wrap; status.TextTrimming = TextTrimming.None;
      System.Windows.Automation.AutomationProperties.SetLiveSetting(status, System.Windows.Automation.AutomationLiveSetting.Polite);
      var statusRow = new DockPanel(); DockPanel.SetDock(dot, Dock.Left); statusRow.Children.Add(dot); statusRow.Children.Add(status);
      panel.Children.Add(new Border { Child = statusRow, Background = Brush("#FBF1DE"), CornerRadius = new CornerRadius(10), Padding = new Thickness(12, 9, 12, 9), Margin = new Thickness(0, 4, 0, 18) });
      var statusCard = (Border)panel.Children[panel.Children.Count - 1];
      var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
      var cancel = LButton("取消", () => window.Close()); cancel.Width = 104; cancel.Margin = new Thickness(0, 0, 10, 0); cancel.IsCancel = true; buttons.Children.Add(cancel);
      Button finish = null;
      Action<string, string, string> show = (message, color, background) => { status.Text = message; status.Foreground = Brush(color); dot.Fill = Brush(color); statusCard.Background = Brush(background); };
      finish = LButton("完成添加", () => Run(async () => {
        finish.IsEnabled = false;
        try {
          var added = await Client.Call("external-add-finish", new { requestId = requestId, name = name.Text });
          finished = true; window.Close(); signature = ""; await Refresh(); ShowDevices();
          Toast(Locale.T("已添加蓝牙设备 ") + Json.Text(added, "name"), 4);
        } catch (Exception error) { show(DisplayError(error.Message), "#C04A5C", "#FBE9EC"); finish.IsEnabled = detected; }
      }));
      finish.Width = 124; finish.Style = (Style)FindResource("Primary"); finish.IsEnabled = false; buttons.Children.Add(finish); panel.Children.Add(buttons);
      var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1.5) };
      timer.Tick += async delegate {
        if (checking || finished) return; checking = true;
        try {
          var result = await Client.Call("external-add-status", new { requestId = requestId });
          detected = Json.Flag(result, "detected"); finish.IsEnabled = detected;
          if (detected) show(Locale.T("已检测到新的蓝牙连接，可以完成添加。"), "#2F8566", "#E3F3ED");
          else if (Json.Number(result, "count", 0) > 1) show(Locale.T("检测到多个尚未绑定的蓝牙连接，请只保留要添加的设备。"), "#C04A5C", "#FBE9EC");
          else if (Json.Number(result, "count", 0) == 1) show(Locale.T("设备已连接，正在等待键鼠通道就绪…"), "#9A6E1F", "#FBF1DE");
          else show(Locale.T("正在等待设备连接…"), "#9A6E1F", "#FBF1DE");
        } catch (Exception error) { detected = false; finish.IsEnabled = false; show(DisplayError(error.Message), "#C04A5C", "#FBE9EC"); timer.Stop(); }
        finally { checking = false; }
      };
      window.Closed += delegate {
        timer.Stop(); externalAddWindow = null;
        if (!finished) Run(async () => { await Client.Call("external-add-cancel", new { requestId = requestId }); });
      };
      timer.Start(); window.Show();
    }
  }
}
