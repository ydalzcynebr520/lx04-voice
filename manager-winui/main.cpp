#include "core.h"
#include <commctrl.h>
#include <shellapi.h>
#include <dwmapi.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.UI.h>
#include <winrt/Windows.UI.Text.h>
#include <winrt/Windows.System.h>
#include <winrt/Windows.Storage.Streams.h>
#include <winrt/Windows.Graphics.Imaging.h>
#include <winrt/Windows.UI.ViewManagement.h>
#include <winrt/Microsoft.UI.Xaml.Media.Animation.h>
#include <winrt/Microsoft.UI.h>
#include <winrt/Microsoft.UI.Text.h>
#include <winrt/Microsoft.UI.Dispatching.h>
#include <winrt/Microsoft.UI.Xaml.h>
#include <winrt/Microsoft.UI.Xaml.Controls.h>
#include <winrt/Microsoft.UI.Xaml.Controls.Primitives.h>
#include <winrt/Microsoft.UI.Xaml.Media.h>
#include <winrt/Microsoft.UI.Xaml.Media.Imaging.h>
#include <winrt/Microsoft.UI.Xaml.Shapes.h>
#include <winrt/Microsoft.UI.Xaml.Input.h>
#include <winrt/Microsoft.UI.Xaml.Markup.h>
#include <winrt/Microsoft.UI.Xaml.XamlTypeInfo.h>
#include <winrt/Microsoft.UI.Xaml.Automation.h>
#include <microsoft.ui.xaml.window.h>
#include <cmath>

STDAPI WindowsAppRuntime_EnsureIsLoaded();
namespace ui {
using namespace lx;
using Page=lx::Page;
using namespace winrt;
using namespace Microsoft::UI::Xaml;
using namespace Microsoft::UI::Xaml::Controls;
using namespace Microsoft::UI::Xaml::Markup;
using namespace Microsoft::UI::Xaml::Media;
using namespace Microsoft::UI::Xaml::Media::Imaging;
using namespace Windows::Storage::Streams;
using Microsoft::UI::Dispatching::DispatcherQueue;
using Microsoft::UI::Dispatching::DispatcherQueueTimer;
using Action=std::function<void()>;
using Work=std::function<Fields(Context const&)>;
using Callback=std::function<void(Fields const&)>;
using Color=Windows::UI::Color;
constexpr auto title=L"LX04 管理中心";
constexpr auto offlineTitle=L"LX04 管理中心 (offline)";
constexpr auto mutexName=L"Local\\LX04ManagerDesktop";
constexpr int ink=0xf2f6fc,soft=0xb7c3d3,muted=0x93a4ba,base=0x10141d,rail=0x151b26,
              panel=0x1b2230,stroke=0x2c3749,blue=0x86b5ff,mint=0x68dfc8,warn=0xffbd86,bad=0xff939b;
constexpr UINT trayMessage=WM_APP+41,restoreMessage=WM_APP+42;
const std::array<S,pageCount> names{L"总览",L"麦克风与服务",L"设备与权限",L"大爱AI",L"设置"};
const std::array<S,pageCount> glyphs{L"\uE80F",L"\uE720",L"\uE8CC",L"\uE99A",L"\uE713"};
struct Options {
    Config cfg;bool smoke=false,minimized=false,capture=false,offline=false;S warning;
    bool targetReady=true;
    bool initialTray=true;
    Path captureDir,smokeLog;
    Handle smokeInstance;
} options;
int exitCode=1;
void report(S const& message){
    auto text=to_string(message+L"\r\n");
    OutputDebugStringW(message.c_str());
    if(options.smoke){
        try{if(options.smokeInstance)atomicWrite(smokeOutput(options.smokeLog),text);}
        catch(...){
            exitCode=1;
            auto error=L"无法写入冒烟日志，请检查目录权限 · "+errorText()+L"\r\n";
            OutputDebugStringW(error.c_str());text+=to_string(error);
        }
        DWORD n{};WriteFile(GetStdHandle(STD_OUTPUT_HANDLE),text.data(),(DWORD)text.size(),&n,nullptr);
    }else MessageBoxW(nullptr,message.c_str(),title,MB_ICONERROR);
}
Color rgb(int v,BYTE a=255){return {a,BYTE(v>>16),BYTE(v>>8),BYTE(v)};}
SolidColorBrush paint(int v){return SolidColorBrush(rgb(v));}
LinearGradientBrush gradient(int a,int b){
    LinearGradientBrush brush;brush.StartPoint({0,0});brush.EndPoint({1,0.68f});
    GradientStop start,end;start.Color(rgb(a));end.Color(rgb(b));end.Offset(1);
    brush.GradientStops().Append(start);brush.GradientStops().Append(end);return brush;
}
Thickness pad(double x,double y){return {x,y,x,y};}
CornerRadius roundness(double r){return {r,r,r,r};}
void show(UIElement const& el,bool visible){el.Visibility(visible?Visibility::Visible:Visibility::Collapsed);}
template<class T> T add(Panel const& parent,T const& child){parent.Children().Append(child);return child;}
void col(Grid const& g,double width=0){
    ColumnDefinition c;
    c.Width({width>0?width:width<0?-width:1,width>0?GridUnitType::Pixel:width<0?GridUnitType::Star:GridUnitType::Auto});
    g.ColumnDefinitions().Append(c);
}
void row(Grid const& g,bool stretch=false){
    RowDefinition r;r.Height({1,stretch?GridUnitType::Star:GridUnitType::Auto});g.RowDefinitions().Append(r);
}
Grid columns(std::initializer_list<double> widths,double gap=12){
    Grid g;g.ColumnSpacing(gap);for(double w:widths)col(g,w);return g;
}
template<class T> T put(Grid const& g,T const& x,int c,int r=0){
    Grid::SetColumn(x,c);Grid::SetRow(x,r);return add(g,x);
}
StackPanel stack(double gap=8,bool horizontal=false){
    StackPanel s;s.Spacing(gap);if(horizontal)s.Orientation(Orientation::Horizontal);return s;
}
StackPanel line(Panel const& p,double gap=8){return add(p,stack(gap,true));}
TextBlock label(S const& text,double size=14,int color=ink,int weight=400){
    TextBlock t;t.Text(text);t.FontSize(size);t.FontWeight({(uint16_t)weight});t.Foreground(paint(color));
    t.VerticalAlignment(VerticalAlignment::Center);t.TextWrapping(TextWrapping::Wrap);return t;
}
TextBlock note(Panel const& p,S const& text,int color=muted){return add(p,label(text,13,color));}
FontIcon icon(S const& glyph,int color=soft,double size=16){
    FontIcon f;f.Glyph(glyph);f.FontFamily(FontFamily(L"Segoe Fluent Icons, Segoe MDL2 Assets"));
    f.Foreground(paint(color));f.FontSize(size);return f;
}
Border box(UIElement const& child,int bg=panel,double x=20,double y=17,double radius=12){
    Border b;b.Background(paint(bg));b.CornerRadius(roundness(radius));b.Padding(pad(x,y));b.Child(child);
    b.BorderBrush(paint(stroke));b.BorderThickness(pad(1,1));return b;
}
StackPanel card(Panel const& p,S const& heading,S const& glyph=L""){
    auto s=stack(12);add(p,box(s));
    if(!heading.empty()){
        auto h=line(s,9);if(!glyph.empty())add(h,icon(glyph,blue,16));add(h,label(heading,16,ink,600));
    }
    return s;
}
// Two equal columns become full-width rows when the viewport narrows.
Grid pairGrid(Panel const& p,double breakpoint=740){
    auto g=add(p,columns({-1,-1},14));row(g);row(g);
    g.SizeChanged([breakpoint](winrt::Windows::Foundation::IInspectable const& sender,SizeChangedEventArgs const& args){
        auto grid=sender.as<Grid>();
        bool narrow=args.NewSize().Width<breakpoint;
        if(grid.Children().Size()!=2 || Grid::GetRow(grid.Children().GetAt(1).as<FrameworkElement>())==int(narrow))return;
        grid.RowSpacing(narrow?14:0);
        for(int i=0;i<2;++i){
            auto item=grid.Children().GetAt(i).as<FrameworkElement>();
            Grid::SetRow(item,narrow?i:0);Grid::SetColumn(item,narrow?0:i);Grid::SetColumnSpan(item,narrow?2:1);
        }
    });
    return g;
}
TextBox field(Panel const& p,S header,S value={},S hint={}){
    TextBox t;t.Header(box_value(header));t.Text(value);t.PlaceholderText(hint);t.CornerRadius(roundness(6));
    t.IsSpellCheckEnabled(false);return add(p,t);
}
ComboBox combo(Panel const& p,V const& items,int index,double width=150){
    ComboBox c;c.Width(width);
    for(auto const& i:items)c.Items().Append(box_value(i));
    c.SelectedIndex(index);return add(p,c);
}
enum class TaskMode { Cancellable, Protected, PageRead };
struct Desk {
    Window window{nullptr};
    HWND hwnd{};
    DispatcherQueue queue{nullptr};
    DispatcherQueueTimer timer{nullptr};
    Config cfg=options.cfg;
    ControlTarget candidate;
    Startup prefs;
    bool prefsKnown=false;
    Grid root{nullptr},body{nullptr};
    std::array<StackPanel,pageCount> pages{nullptr,nullptr,nullptr,nullptr,nullptr};
    std::vector<Button> nav,locked;
    std::map<S,std::vector<TextBlock>> bindings;
    TextBlock pageName{nullptr},feedback{nullptr},clockLabel{nullptr};
    Button cancelButton{nullptr};
    Button startService{nullptr},stopService{nullptr},restartService{nullptr},copyReport{nullptr};
    bool canStart=false,canStop=false,autoConnect=true;
    S diagnostic,occupancy;
    void serviceButtons();
    void copyDiagnostic();
    ProgressRing ring{nullptr},refreshRing{nullptr};
    bool animate=false,refreshing=false,linkKnown=false,pageRead=false;
    void fade(UIElement const& element,double from=0.6);
    bool visible() const;
    void schedule();
    ScrollViewer viewport{nullptr};
    Page active=Page::Overview;
    TextBox serial{nullptr},adbPath{nullptr},port{nullptr},suite{nullptr},voice{nullptr},aiEdit{nullptr};
    PasswordBox password{nullptr};
    ComboBox seconds{nullptr},aiKey{nullptr};
    ToggleSwitch noSound{nullptr},trayClose{nullptr},login{nullptr},minimize{nullptr},bridgeStart{nullptr},aiBool{nullptr};
    StackPanel editor{nullptr};
    Image screen{nullptr};
    Fields aiValues;
    S history;
    bool busy=false,confirming=false,canCancel=false,closing=false,hidden=false,tray=false,setting=false;
    UINT taskbar=0,trayAttempts=0;int smokeStep=0;unsigned epoch=1;
    ULONGLONG smokeLayoutDeadline=0;
    Windows::Storage::Streams::IBuffer lastFrame{nullptr};
    struct Job{
        bool running=false;ULONGLONG next=0;
        std::shared_ptr<Cancel> cancel;
        std::thread thread;
    };
    static constexpr int user=int(Probe::User);
    std::array<Job,user+1> jobs;
    ~Desk(){for(auto& job:jobs)if(job.thread.joinable())job.thread.join();}
    void build();
    void ensurePage(Page);
    void open(Page);
    void home(StackPanel);
    void audio(StackPanel);
    void devicePage(StackPanel);
    void aiPage(StackPanel);
    void settingsPage(StackPanel);
    void fillForm(Config const&);
    Config form();
    void updateEditor();
    void saveField();
    void refreshPrefs();
    void logs(bool errors);
    void refresh(bool force=false);
    void invalidate(bool reset=true);
    void poll(Probe probe);
    void onProbe(Probe,Fields const&);
    void work(int id,Context ctx,Work task,Callback then={},S caption={});
    void act(S caption,Work task,Callback then={},TaskMode mode=TaskMode::Cancellable,bool localOnly=false);
    void bridge(Service op);
    void control(int op);
    void deviceAction(Command op,S name,S warning={});
    void shot();
    void simulate(bool full);
    void lock(bool on);
    void status(S text,bool error=false,bool record=true);
    void launch(S path);
    void guard(Action const& fn) noexcept;
    void confirm(S heading,S detail,Action fn);
    void dialog(S heading,S detail);
    void post(Action fn) noexcept;
    void addTray();
    void bubble(S const& message);
    void trayMenu();
    void restore();
    void hide();
    void quit();
    void start();
    void tick();
    void finishSmoke(bool ok,S message);
    fire_and_forget renderProbe();
    static LRESULT CALLBACK proc(HWND,UINT,WPARAM,LPARAM,UINT_PTR,DWORD_PTR);
    TextBlock bind(Panel const& p,S const& key,double size=14,int color=soft,int weight=400,S placeholder=L"读取中…"){
        if(options.offline&&placeholder==L"读取中…")placeholder=L"未检测";
        auto t=add(p,label(placeholder,size,color,weight));show(t,!placeholder.empty());
        bindings[key].push_back(t);return t;
    }
    void set(S const& key,S text){
        auto it=bindings.find(key);if(it==bindings.end())return;
        for(auto& t:it->second){
            if(t.Text()==text)continue;
            t.Text(text);show(t,!text.empty());
            if(t.FontWeight().Weight>=600){
                int color=ink;
                if(text==L"在线"||text==L"已连接"||text==L"运行中"||text==L"已授权"||text==L"采集中"||text==L"已配对"||text==L"就绪")color=mint;
                else if(text==L"未响应"||text==L"未授权"||text==L"已停止"||text==L"未运行"||text==L"离线"||text==L"未部署"||text==L"端口不符"||text==L"未配对"||text==L"互斥量占用"
                        ||text==L"未就绪"||text==L"未连接"||text==L"未检测到"||text.starts_with(L"缺少"))color=warn;
                else if(text.find(L"异常")!=S::npos||text==L"重复实例"||text==L"不可用")color=bad;
                t.Foreground(paint(color));
            }
        }
    }
    void apply(Fields const& data){for(auto const& [key,value]:data)set(key,value);}
    void fact(Panel const& p,S title,S key){
        auto g=add(p,columns({94,-1},6));put(g,label(title,13,muted),0);
        auto t=bind(g,key,14,ink,600);Grid::SetColumn(t,1);t.IsTextSelectionEnabled(true);
    }
    Button button(Panel const& p,S text,Action fn,S glyph={},bool primary=false,bool block=true){
        Button b;b.CornerRadius(roundness(7));b.Padding(pad(12,8));b.MinHeight(36);
        b.Background(paint(primary?0x85b6ff:0x273143));b.BorderBrush(paint(primary?0x93c0ff:0x364358));
        auto row=stack(7,true);int color=primary?0x0c2243:ink;
        if(!glyph.empty())add(row,icon(glyph,primary?color:soft,14));
        add(row,label(text,13.5,color,primary?600:400));
        b.Content(row);Automation::AutomationProperties::SetName(b,text);
        b.Click([this,fn](auto&&,auto&&){guard(fn);});
        if(block){locked.push_back(b);b.IsEnabled(!busy&&(!options.offline||options.smoke));}
        return add(p,b);
    }
    ToggleSwitch toggle(Panel const& p,S text,bool on){
        ToggleSwitch t;t.Header(box_value(text));Automation::AutomationProperties::SetName(t,text);t.OnContent(box_value(L"开"));t.OffContent(box_value(L"关"));t.IsOn(on);return add(p,t);
    }
    void cmd(Panel const& row,S name,Command op,S warning={},bool primary=false){
        button(row,name,[=,this]{deviceAction(op,name,warning);},{},primary);
    }
};
std::unique_ptr<Desk> desktop;
#include "pages.inl"
#include "tasks.inl"
#include "window.inl"
} // namespace ui

int WINAPI wWinMain(HINSTANCE,HINSTANCE,PWSTR,int){
    try{return ui::runApp();}
    catch(...){ui::report(lx::errorText());return 1;}
}
