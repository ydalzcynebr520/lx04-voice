NOTIFYICONDATAW iconData(HWND hwnd){
    NOTIFYICONDATAW data{};data.cbSize=sizeof data;data.hWnd=hwnd;data.uID=1;return data;
}
void Desk::addTray(){
    auto data=iconData(hwnd);data.uFlags=NIF_ICON|NIF_MESSAGE|NIF_TIP|NIF_SHOWTIP;
    data.uCallbackMessage=trayMessage;
    data.hIcon=LoadIconW(GetModuleHandleW(nullptr),MAKEINTRESOURCEW(101));
    if(!data.hIcon)data.hIcon=LoadIconW(nullptr,IDI_APPLICATION);
    wcscpy_s(data.szTip,title);
    ++trayAttempts;
    tray=Shell_NotifyIconW(NIM_ADD,&data)!=FALSE || Shell_NotifyIconW(NIM_MODIFY,&data)!=FALSE;
    if(tray){
        data.uVersion=NOTIFYICON_VERSION_4;
        Shell_NotifyIconW(NIM_SETVERSION,&data);
    }else if(hidden&&trayAttempts>=12){
        restore();
        status(L"托盘暂不可用，窗口已保留。",true);
    }
}
void Desk::bubble(S const& text){
    if(!tray)return;
    auto data=iconData(hwnd);data.uFlags=NIF_INFO;
    wcscpy_s(data.szInfoTitle,title);wcsncpy_s(data.szInfo,text.c_str(),_TRUNCATE);
    data.dwInfoFlags=NIIF_INFO|NIIF_NOSOUND;
    Shell_NotifyIconW(NIM_MODIFY,&data);
}
void Desk::restore(){
    bool resume=hidden||IsIconic(hwnd);
    hidden=false;ShowWindow(hwnd,SW_RESTORE);window.Activate();SetForegroundWindow(hwnd);
    if(resume)refresh(true);
}
void Desk::hide(){
    if(!tray)addTray();
    if(!tray){restore();status(L"托盘不可用，窗口已保留。可在设置中退出。",true);return;}
    hidden=true;invalidate();schedule();ShowWindow(hwnd,SW_HIDE);bubble(L"管理中心已在托盘运行。单击恢复，右键可管理服务或退出。");
}
void Desk::quit(){
    if(closing)return;
    if(busy){status(canCancel?L"请先取消当前任务，等待清理完成后退出":L"请等待操作完成后退出",true);return;}
    closing=true;timer.Stop();invalidate();
    if(tray){auto data=iconData(hwnd);Shell_NotifyIconW(NIM_DELETE,&data);tray=false;}
    window.Close();
}
void Desk::trayMenu(){
    HMENU menu=CreatePopupMenu();if(!menu)return;
    AppendMenuW(menu,MF_STRING,1,L"显示管理中心");
    AppendMenuW(menu,MF_SEPARATOR,0,nullptr);
    UINT flags=MF_STRING|((busy||confirming||options.offline)?MF_GRAYED:0);
    AppendMenuW(menu,flags,2,L"检查服务");AppendMenuW(menu,flags,3,L"启动服务");
    AppendMenuW(menu,flags,4,L"停止服务");AppendMenuW(menu,flags,5,L"重启服务");
    AppendMenuW(menu,MF_SEPARATOR,0,nullptr);AppendMenuW(menu,MF_STRING,6,L"退出");
    SetMenuDefaultItem(menu,1,FALSE);
    POINT point{};GetCursorPos(&point);SetForegroundWindow(hwnd);
    int id=TrackPopupMenuEx(menu,TPM_RETURNCMD|TPM_RIGHTBUTTON|TPM_NONOTIFY,point.x,point.y,hwnd,nullptr);
    DestroyMenu(menu);PostMessageW(hwnd,WM_NULL,0,0);
    if(id==1)restore();
    if(id>=2&&id<=5)bridge(Service(id-2));
    if(id==6)quit();
}
LRESULT CALLBACK Desk::proc(HWND w,UINT msg,WPARAM wp,LPARAM lp,UINT_PTR id,DWORD_PTR ref){
    auto self=reinterpret_cast<Desk*>(ref);
    try{
        if(msg==WM_NCDESTROY){
            RemoveWindowSubclass(w,proc,id);
        }else if(!self->closing){
            if(self->taskbar && msg==self->taskbar && !options.smoke){
                self->post([self]{self->trayAttempts=0;self->addTray();self->schedule();});return 0;
            }
            if(msg==WM_GETMINMAXINFO){
                auto r=DefSubclassProc(w,msg,wp,lp);
                auto info=reinterpret_cast<MINMAXINFO*>(lp);auto dpi=GetDpiForWindow(w);
                info->ptMinTrackSize={MulDiv(860,dpi,96),MulDiv(570,dpi,96)};return r;
            }
            if(msg==restoreMessage){
                if(!options.smoke)self->post([self]{self->restore();});
                return 1;
            }
            if(msg==trayMessage){
                auto event=LOWORD(lp);
                if(event==NIN_SELECT||event==NIN_KEYSELECT||event==NIN_BALLOONUSERCLICK||event==WM_LBUTTONUP)
                    self->post([self]{self->restore();});
                else if(event==WM_CONTEXTMENU||event==WM_RBUTTONUP)self->post([self]{self->trayMenu();});
                return 0;
            }
            if(msg==WM_SIZE&&wp==SIZE_MINIMIZED&&!options.smoke&&!self->hidden)
                self->post([self]{if(IsIconic(self->hwnd)&&!self->hidden)self->hide();});
            if(msg==WM_CLOSE){
                self->post([self]{
                    if(options.smoke)self->finishSmoke(false,L"窗口提前关闭");
                    else if(self->prefs.tray)self->hide();else self->quit();
                });return 0;
            }
        }
    }catch(...){}
    return DefSubclassProc(w,msg,wp,lp);
}
void Desk::start(){
    queue=DispatcherQueue::GetForCurrentThread();
    window=Window();
    check_hresult(window.as<IWindowNative>()->get_WindowHandle(&hwnd));
    taskbar=RegisterWindowMessageW(L"TaskbarCreated");
    BOOL dark=TRUE;DwmSetWindowAttribute(hwnd,DWMWA_USE_IMMERSIVE_DARK_MODE,&dark,sizeof dark);
    COLORREF c=RGB(21,27,38);DwmSetWindowAttribute(hwnd,DWMWA_CAPTION_COLOR,&c,sizeof c);
    HICON logo=LoadIconW(GetModuleHandleW(nullptr),MAKEINTRESOURCEW(101));
    if(logo){SendMessageW(hwnd,WM_SETICON,ICON_BIG,(LPARAM)logo);SendMessageW(hwnd,WM_SETICON,ICON_SMALL,(LPARAM)logo);}
    RECT area{};SystemParametersInfoW(SPI_GETWORKAREA,0,&area,0);
    int scale=GetDpiForWindow(hwnd);
    int width=std::min(int(area.right-area.left),MulDiv(1190,scale,96));
    int height=std::min(int(area.bottom-area.top),MulDiv(866,scale,96));
    SetWindowPos(hwnd,nullptr,(area.left+area.right-width)/2,(area.top+area.bottom-height)/2,width,height,SWP_NOZORDER|SWP_NOACTIVATE);
    animate=!options.offline&&Windows::UI::ViewManagement::UISettings().AnimationsEnabled();
    build();window.Content(root);
    check(SetWindowSubclass(hwnd,proc,1,reinterpret_cast<DWORD_PTR>(this)));
    timer=queue.CreateTimer();timer.IsRepeating(false);timer.Interval(options.capture?400ms:260ms);
    timer.Tick([this](auto&&,auto&&){try{tick();}catch(...){if(options.smoke)finishSmoke(false,errorText());else status(errorText(),true);}});
    hidden=options.minimized&&!options.smoke;
    if(options.smoke)root.IsHitTestVisible(false);
    open(Page::Overview);
    window.Title(options.smoke?L"LX04 smoke test":options.offline?offlineTitle:title);
    if(!hidden)window.Activate();
    if(options.offline){
        clockLabel.Text(L"离线预览");
        status(L"离线预览   ·   已暂停自动检查和设备操作",false,false);
    }else{
        prefs.tray=options.initialTray;
        if(!options.warning.empty())status(options.warning,true);
        else status(L"就绪   ·   "+cfg.serial+L"   ·   UDP "+to_wstring(cfg.port),false,false);
    }
    if(options.smoke){coreTests();smokeLayoutDeadline=GetTickCount64()+4000;timer.Start();}
    else {
        exitCode=0;
        // Let XAML present the overview before calling Explorer or starting poll workers.
        queue.TryEnqueue(Microsoft::UI::Dispatching::DispatcherQueuePriority::Low,[this,launchEpoch=epoch]{
            if(!closing)guard([this,launchEpoch]{
                if(!tray)addTray();
                // Navigation may already have started the active page's probes.
                refresh(epoch==launchEpoch);
            });
        });
    }
}
void Desk::finishSmoke(bool ok,S message){
    exitCode=ok?0:1;
    report(ok?L"smoke ok · WinUI 3 · "+to_wstring(pageCount)+L"/"+to_wstring(pageCount)+L" pages rendered · process grouping, config, UDP HMAC and ADPCM passed":L"smoke failed · "+message);
    quit();
}
fire_and_forget Desk::renderProbe(){
    try{
        auto current=pages.at(smokeStep);
        root.UpdateLayout();
        // Activation and the first XAML layout can finish after the smoke timer fires.
        if(!current.IsLoaded()||current.ActualWidth()<=250||current.ActualHeight()<=80){
            require(GetTickCount64()<smokeLayoutDeadline,L"页面布局为空");
            if(!IsWindowVisible(hwnd))ShowWindow(hwnd,SW_SHOWNOACTIVATE);
            timer.Start();co_return;
        }
        RenderTargetBitmap bitmap;
        if(options.capture)co_await bitmap.RenderAsync(root);
        else co_await bitmap.RenderAsync(current,320,0);
        auto pixels=co_await bitmap.GetPixelsAsync();
        if(closing)co_return;
        require(pixels.Length()>1024,L"未捕获到渲染结果");
        auto bytes=pixels.data();
        int light=0,dark=0;
        for(uint32_t i=0;i+3<pixels.Length();i+=4){
            if(bytes[i+3]>100){
                if(bytes[i+1]>135)++light;
                if(bytes[i+1]<90)++dark;
            }
        }
        require(light>=12 && dark>200,L"页面像素异常");
        if(options.capture){
            // Default WinUI button and switch brushes can animate even with our fades off.
            // Wait for consecutive identical frames, without modifying the captured pixels.
            if(!lastFrame || lastFrame.Length()!=pixels.Length() ||
               !std::equal(bytes,bytes+pixels.Length(),lastFrame.data())){
                require(GetTickCount64()<smokeLayoutDeadline,L"等待页面像素稳定超时");
                lastFrame=pixels;timer.Start();co_return;
            }
            lastFrame=nullptr;
            using namespace Windows::Graphics::Imaging;
            InMemoryRandomAccessStream encoded;
            auto png=co_await BitmapEncoder::CreateAsync(BitmapEncoder::PngEncoderId(),encoded);
            png.SetPixelData(BitmapPixelFormat::Bgra8,BitmapAlphaMode::Premultiplied,bitmap.PixelWidth(),bitmap.PixelHeight(),
                             96,96,{bytes,bytes+pixels.Length()});
            co_await png.FlushAsync();
            encoded.Seek(0);uint32_t n=uint32_t(encoded.Size());
            auto data=co_await encoded.ReadAsync(Windows::Storage::Streams::Buffer(n),n,InputStreamOptions::None);
            auto folder=smokeOutput(options.captureDir);
            atomicWrite(checked(folder,to_wstring(smokeStep)+L".png"),
                        std::string_view((char*)data.data(),data.Length()));
        }
        smokeStep++;
        if(smokeStep>=pageCount){finishSmoke(true,{});co_return;}
        open(Page(smokeStep));smokeLayoutDeadline=GetTickCount64()+4000;timer.Start();
    }catch(...){if(!closing)finishSmoke(false,names.at(std::min(pageCount-1,smokeStep))+L" · "+errorText());}
}
void Desk::tick(){
    if(closing)return;
    if(options.smoke){renderProbe();return;}
    if(!tray&&trayAttempts<12)addTray();
    refresh();
}
struct App : ApplicationT<App,IXamlMetadataProvider>{
    XamlTypeInfo::XamlControlsXamlMetaDataProvider provider;
    IXamlType GetXamlType(Windows::UI::Xaml::Interop::TypeName const& t){return provider.GetXamlType(t);}
    IXamlType GetXamlType(hstring const& t){return provider.GetXamlType(t);}
    com_array<XmlnsDefinition> GetXmlnsDefinitions(){return provider.GetXmlnsDefinitions();}
    void OnLaunched(LaunchActivatedEventArgs const&){
        try{
            Resources().MergedDictionaries().Append(XamlControlsResources());
            desktop=std::make_unique<Desk>();desktop->start();
        }catch(...){
            exitCode=1;report(L"初始化失败 · "+errorText());
            if(desktop){desktop->closing=true;desktop->invalidate();if(desktop->window)desktop->window.Close();}
            Exit();
        }
    }
};
int runApp(){
    int argc=0;auto argv=CommandLineToArgvW(GetCommandLineW(),&argc);
    check(argv!=nullptr);V args(argv+1,argv+argc);LocalFree(argv);
    options.smoke=std::find(args.begin(),args.end(),L"--smoke-test")!=args.end();
    options.offline=options.smoke||std::find(args.begin(),args.end(),L"--offline")!=args.end();
#ifdef LX04_OFFLINE_TEST
    options.offline=true;
#endif
    options.minimized=std::find(args.begin(),args.end(),L"--minimized")!=args.end();
    bool login=std::find(args.begin(),args.end(),L"--login")!=args.end();
    if(options.smoke){
        for(size_t i=0;i<args.size();++i){
            auto name=args[i];
            if(name==L"--smoke-log"||name==L"--capture-dir"){
                require(++i<args.size(),L"冒烟输出参数缺少路径");
                auto path=smokeOutput(trim(args[i]));
                if(name==L"--smoke-log")options.smokeLog=path;
                else{options.captureDir=path;options.capture=true;}
            }else if(name==L"--capture")options.capture=true;
            else if(name==L"--serial"||name==L"--adb"||name==L"--control-port"||name==L"--suite-root")++i;
        }
        if(options.smokeLog.empty())options.smokeLog=smokeLogFile();
        if(options.capture&&options.captureDir.empty())options.captureDir=captureDir();
    }
    auto instanceName=options.smoke?L"Local\\LX04ManagerSmoke":options.offline?L"Local\\LX04ManagerOffline":mutexName;
    Handle instance{CreateMutexW(nullptr,FALSE,instanceName)};auto code=GetLastError();
    if(!instance)winrt::throw_last_error();
    if(code==ERROR_ALREADY_EXISTS){
        if(options.smoke){report(L"smoke failed · 已有管理中心实例");return 2;}
        // A delayed login launch must not foreground a window the user already hid.
        if(options.minimized||login)return 0;
        auto deadline=GetTickCount64()+10000;
        while(GetTickCount64()<deadline){
            if(auto w=FindWindowW(nullptr,options.offline?offlineTitle:title)){
                DWORD pid=0;GetWindowThreadProcessId(w,&pid);AllowSetForegroundWindow(pid);
                // The window can exist briefly before the restore handler is registered.
                DWORD_PTR acknowledged=0;
                if(SendMessageTimeoutW(w,restoreMessage,0,0,SMTO_ABORTIFHUNG|SMTO_BLOCK,1500,&acknowledged)&&acknowledged)return 0;
            }
            Sleep(85);
        }
        return 2;
    }
    if(options.smoke)options.smokeInstance=std::move(instance);
    check_hresult(WindowsAppRuntime_EnsureIsLoaded());
    init_apartment(apartment_type::single_threaded);
    WSADATA data{};require(WSAStartup(MAKEWORD(2,2),&data)==0,L"Winsock 初始化失败");
    if(!options.offline){
        try{options.cfg=Config::load(options.warning,registryTray,&options.initialTray);}
        catch(...){options.targetReady=false;options.warning=L"读取配置失败 · "+errorText();}
    }
    bool serialOverride=false,portOverride=false;
    for(size_t i=0;i<args.size();i++){
        auto name=args[i];
        if(name==L"--minimized"){options.minimized=true;continue;}
        if(name==L"--smoke-test"||name==L"--offline"||name==L"--login")continue;
        if(name==L"--capture"&&options.smoke){options.capture=true;continue;}
        require(i+1<args.size(),L"启动参数缺少值");
        auto value=trim(args[++i]);
        if(options.smoke&&(name==L"--capture-dir"||name==L"--smoke-log"))continue;
        if(name==L"--serial"){options.cfg.serial=value;serialOverride=true;}
        else if(name==L"--adb")options.cfg.adb=value;
        else if(name==L"--control-port"){options.cfg.port=integer(value,1,65535);portOverride=true;}
        else if(name==L"--suite-root")options.cfg.suite=value;
        else fail(L"未知的命令行选项");
    }
    options.cfg.validate();
    if(!options.targetReady && serialOverride && portOverride){
        options.targetReady=true;
        options.warning=L"本次使用命令行指定的序列号和端口 · "+options.warning;
    }
    Application::Start([](auto&&){make<App>();});
    if(desktop){desktop->closing=true;desktop->invalidate();desktop.reset();}
    WSACleanup();return exitCode;
}
