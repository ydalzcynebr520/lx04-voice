// Each visual tree is created on first navigation and reused.
void Desk::fade(UIElement const& element,double from){
    if(!animate||!visible())return;
    using namespace Microsoft::UI::Xaml::Media::Animation;
    DoubleAnimation alpha;
    alpha.From(from);alpha.To(1.0);alpha.Duration(Duration{160ms,DurationType::TimeSpan});alpha.FillBehavior(FillBehavior::Stop);
    Storyboard::SetTarget(alpha,element);Storyboard::SetTargetProperty(alpha,L"Opacity");
    Storyboard story;story.Children().Append(alpha);story.Begin();
}
void Desk::build(){
    root=Grid();root.RequestedTheme(ElementTheme::Dark);root.Background(paint(base));
    col(root,192);col(root,-1);
    auto left=put(root,Grid(),0);left.Background(paint(rail));row(left);row(left,true);row(left);
    auto brand=put(left,stack(13,true),0);brand.Margin({25,24,0,36});
    auto wave=stack(3,true);wave.VerticalAlignment(VerticalAlignment::Center);
    for(int h:{10,21,29,17,9}){
        Border bar;bar.Width(3);bar.Height(h);bar.CornerRadius(roundness(2));bar.Background(gradient(mint,blue));add(wave,bar);
    }
    add(brand,wave);auto identity=add(brand,stack(0));
    add(identity,label(L"LX04",21,ink,700));add(identity,label(L"管理中心",13,muted));
    auto menu=put(left,stack(7),0,1);menu.Margin(pad(12,0));
    auto foot=put(left,stack(12),0,2);foot.Margin({12,0,12,18});
    add(menu,label(L"工作区",12,muted,500)).Margin({14,0,0,5});
    for(int i=0;i<pageCount;i++){
        auto b=button(Page(i)==Page::Settings?foot:menu,names[i],[this,i]{open(Page(i));},glyphs[i],false,false);
        b.HorizontalAlignment(HorizontalAlignment::Stretch);b.HorizontalContentAlignment(HorizontalAlignment::Left);
        b.Padding(pad(15,12));b.CornerRadius(roundness(8));
        b.Content().as<StackPanel>().Spacing(13);
        nav.push_back(b);
    }
    auto right=put(root,Grid(),1);row(right);row(right,true);row(right);
    auto heading=put(right,columns({-1,0}),0);heading.Margin({27,22,26,20});
    pageName=put(heading,label(names[0],28,ink,600),0);
    auto bar=put(heading,stack(10,true),1);
    refreshRing=add(bar,ProgressRing());refreshRing.Width(16);refreshRing.Height(16);
    refreshRing.IsActive(false);show(refreshRing,false);
    clockLabel=add(bar,label(L"",12,muted));clockLabel.Margin({0,0,4,0});
    button(bar,L"刷新",[this]{refresh(true);},L"\uE72C",false,false);
    button(bar,L"收至托盘",[this]{hide();},L"\uE921",false,false);
    viewport=put(right,ScrollViewer(),0,1);
    viewport.HorizontalScrollMode(ScrollMode::Disabled);viewport.HorizontalScrollBarVisibility(ScrollBarVisibility::Disabled);
    viewport.HorizontalContentAlignment(HorizontalAlignment::Stretch);
    viewport.VerticalScrollBarVisibility(ScrollBarVisibility::Auto);
    body=Grid();body.Margin({26,0,26,22});body.MaxWidth(1250);viewport.Content(body);
    auto strip=columns({0,-1,0,0},10);auto bottom=put(right,box(strip,0x171e2a,17,8,0),0,2);
    bottom.BorderThickness({0,1,0,0});
    ring=put(strip,ProgressRing(),0);ring.Width(16);ring.Height(16);ring.IsActive(false);show(ring,false);
    feedback=put(strip,label(L"就绪",13,soft),1);feedback.TextTrimming(TextTrimming::CharacterEllipsis);
    feedback.TextWrapping(TextWrapping::NoWrap);feedback.IsTextSelectionEnabled(true);
    cancelButton=button(strip,L"取消任务",[this]{if(busy&&canCancel){jobs[user].cancel->stop=true;status(L"正在取消…");}},L"",false,false);
    Grid::SetColumn(cancelButton,2);show(cancelButton,false);
    auto logBtn=button(strip,L"任务记录",[this]{dialog(L"本次任务记录",history.empty()?L"暂无操作记录":history);},L"\uE81C",false,false);
    Grid::SetColumn(logBtn,3);
    root.KeyDown([this](auto&&,Input::KeyRoutedEventArgs const& args){
        if(args.Key()==Windows::System::VirtualKey::F5){args.Handled(true);guard([this]{refresh(true);});}
    });
}
void Desk::ensurePage(Page page){
    auto& slot=pages.at(int(page));
    if(slot)return;
    auto p=stack(16);
    if(!options.targetReady)
        bind(p,L"targetWarning",14,warn,600,L"配置读取失败，设备操作和网络探测已暂停。请在设置中核对并保存连接，或修复配置后重启。");
    switch(page){
    case Page::Overview: home(p);break;
    case Page::Audio: audio(p);break;
    case Page::Device: devicePage(p);break;
    case Page::AI: aiPage(p);break;
    case Page::Settings:
        settingsPage(p);
        for(auto& control:{login,minimize,trayClose,bridgeStart})control.IsEnabled(!busy&&options.smoke);
        break;
    }
    set(L"serial",cfg.serial);
    set(L"port",to_wstring(cfg.port));
    show(p,false);add(body,p);slot=p;
}
void Desk::open(Page page){
    if(active==page&&pages[int(page)])return;
    ensurePage(page);
    active=page;
    for(int i=0;i<pageCount;i++){
        bool here=i==int(page);
        if(pages[i])show(pages[i],here);
        nav[i].Background(paint(here?0x253c5a:rail));
        nav[i].BorderBrush(paint(here?0x345276:rail));
        auto inner=nav[i].Content().as<StackPanel>();
        inner.Children().GetAt(0).as<FontIcon>().Foreground(paint(here?blue:muted));
        inner.Children().GetAt(1).as<TextBlock>().Foreground(paint(here?ink:soft));
    }
    pageName.Text(names[int(page)]);
    auto zero=box_value(0.).as<Windows::Foundation::IReference<double>>();
    viewport.ChangeView(zero,zero,nullptr,true);
    fade(pages[int(page)]);fade(nav[int(page)],0.45);
    if(!options.smoke&&IsWindowVisible(hwnd))refresh(true);
}
// An original device illustration, drawn in device-independent XAML coordinates.
static Grid speakerArt(){
    Grid art;art.Width(242);art.Height(156);
    auto shape=[&](double width,double height,double y,double r,int a,int b){
        Border x;x.Width(width);x.Height(height);x.CornerRadius(roundness(r));
        x.Margin({0,y,0,0});x.VerticalAlignment(VerticalAlignment::Top);x.Background(gradient(a,b));add(art,x);return x;
    };
    shape(191,121,24,23,0x152334,0x0d1725);
    auto face=shape(193,117,19,22,0x566984,0x263649);
    face.BorderThickness(pad(1,1));face.BorderBrush(paint(0x748ca7));
    auto display=shape(181,87,25,17,0x101b35,0x142141);
    Grid waves;display.Child(waves);
    for(int k=0;k<7;k++){
        Shapes::Polyline path;path.Stroke(paint(k<3?0x649dff:0x64e1cf));path.Opacity(0.3+0.1*k);
        path.StrokeThickness(1.35);PointCollection points;
        for(int x=0;x<=164;x+=2){
            double envelope=std::pow(std::sin(x*3.14159/164),1.7);
            double y=44+envelope*(23*std::sin(x*.065+k*.41)+5*std::cos(x*.15-k*.23));
            points.Append({float(x+8),float(y)});
        }
        path.Points(points);add(waves,path);
    }
    shape(47,3,122,1.5,0x83c8ff,0x75e7d5);return art;
}
void Desk::home(StackPanel p){
    auto hero=columns({-1,0});
    auto tile=add(p,box(hero,panel,26,20,15));tile.Background(gradient(0x213858,0x172537));tile.BorderBrush(paint(0x385273));
    auto intro=put(hero,stack(13),0);intro.VerticalAlignment(VerticalAlignment::Center);
    auto titleLine=line(intro,12);add(titleLine,label(L"小爱触屏音箱",24,ink,600));
    auto badge=stack(5,true);add(badge,label(L"ADB",12,soft));bind(badge,L"adb",12,muted,600);
    add(titleLine,box(badge,0x182b42,10,4,12));
    auto meta=add(intro,columns({0,-1},12));bind(meta,L"model",14,soft,400,L"LX04").MaxWidth(140);
    auto serialText=bind(meta,L"serial");Grid::SetColumn(serialText,1);serialText.IsTextSelectionEnabled(true);
    auto shortcuts=line(intro);
    button(shortcuts,L"管理麦克风",[this]{open(Page::Audio);},L"\uE720",true,false);
    button(shortcuts,L"管理设备",[this]{open(Page::Device);},L"\uE8CC",false,false);
    put(hero,speakerArt(),1);
    hero.SizeChanged([](Windows::Foundation::IInspectable const& sender,SizeChangedEventArgs const& args){
        show(sender.as<Grid>().Children().GetAt(1),args.NewSize().Width>=605);
    });
    auto tiles=add(p,columns({-1,-1,-1,-1},14));int index=0;
    auto metric=[&](S name,S key,S glyph){
        auto s=stack(10);put(tiles,box(s,panel,16,16),index++);
        auto r=line(s,8);add(r,icon(glyph,blue,16));add(r,label(name,14,soft));
        auto t=bind(s,key,21,ink,600);t.MaxLines(1);t.TextTrimming(TextTrimming::CharacterEllipsis);
    };
    metric(L"桥接服务",L"bridge",L"\uE839");metric(L"UDP 控制",L"udp",L"\uE701");
    metric(L"麦克风",L"record",L"\uE720");metric(L"原厂唤醒",L"wake",L"\uE767");
    auto half=pairGrid(p);
    auto a=card(half,L"音箱应用",L"\uE8CC"),b=card(half,L"连接与服务",L"\uE701");
    Grid::SetColumn(half.Children().GetAt(1).as<FrameworkElement>(),1);
    fact(a,L"麦克风服务",L"micService");fact(a,L"应用版本",L"micVersion");fact(a,L"大爱AI 核心",L"ai");fact(a,L"核心版本",L"coreVersion");
    fact(b,L"应答地址",L"peer");fact(b,L"控制端口",L"port");fact(b,L"首选桥接",L"bridgeSource");fact(b,L"实例与进程",L"bridgeNote");
    button(a,L"管理大爱AI",[this]{open(Page::AI);},L"\uE99A",false,false);
    button(b,L"连接设置",[this]{open(Page::Settings);},L"\uE713",false,false);
    bind(p,L"deviceNote",13,warn,400,L"");
}
void Desk::audio(StackPanel p){
    auto service=card(p,L"桥接服务",L"\uE839");
    auto state=add(service,columns({0,-1},14));bind(state,L"bridge",16,ink,600);
    Grid::SetColumn(bind(state,L"bridgeNote",13,muted,400,L""),1);
    fact(service,L"监听状态",L"monitor");
    fact(service,L"最近错误",L"bridgeError");
    auto ops=line(service);
    button(ops,L"检查服务",[this]{bridge(Service::Check);},L"\uE9D9");
    startService=button(ops,L"启动服务",[this]{bridge(Service::Start);},L"\uE768",true);
    stopService=button(ops,L"停止服务",[this]{bridge(Service::Stop);});
    restartService=button(ops,L"重启服务",[this]{bridge(Service::Restart);});
    button(ops,L"更新部署",[this]{bridge(Service::Deploy);},L"\uE896");
    auto log=line(service);
    button(log,L"查看日志",[this]{logs(false);},L"\uE9D5");
    button(log,L"最近错误",[this]{logs(true);});
    button(log,L"打开日志目录",[this]{
        act(L"定位日志目录",[](auto& ctx){return Fields{{L"folder",bridgeLogs(ctx.cfg).wstring()}};},
            [this](auto& data){launch(data.at(L"folder"));},TaskMode::PageRead,true);
    },L"\uE8B7");
    copyReport=button(log,L"复制脱敏诊断",[this]{copyDiagnostic();},L"\uE8C8");
    serviceButtons();
    auto pair=pairGrid(p,766);
    auto endpoint=card(pair,L"Windows 音频",L"\uE7F5"),mic=card(pair,L"音箱麦克风",L"\uE720");
    Grid::SetColumn(pair.Children().GetAt(1).as<FrameworkElement>(),1);
    fact(endpoint,L"VB-CABLE",L"cable");fact(endpoint,L"蓝牙音箱",L"bluetooth");
    fact(endpoint,L"系统默认输入",L"default");fact(endpoint,L"CABLE 占用",L"busy");
    fact(endpoint,L"CABLE 进程",L"captureOwner");
    bind(endpoint,L"defaultHint",13,muted,400,L"");
    button(endpoint,L"声音设置",[this]{launch(L"ms-settings:sound");},L"\uE713",false,false);
    fact(mic,L"UDP 控制",L"udp");fact(mic,L"应答地址",L"peer");fact(mic,L"控制端口",L"port");
    note(mic,L"手动开关麦克风前，请先停止桥接服务。");
    auto r=line(mic);
    button(r,L"开启麦克风",[this]{control(1);},L"\uE720");
    button(r,L"关闭麦克风",[this]{control(2);});
    button(r,L"PING",[this]{control(3);});
    auto test=card(p,L"模拟与自检",L"\uE9D9");
    r=line(test,18);auto duration=add(r,stack(5));note(duration,L"模拟时长");seconds=combo(duration,{L"3 秒",L"4 秒",L"5 秒",L"6 秒",L"7 秒",L"8 秒",L"9 秒",L"10 秒"},1,106);
    noSound=toggle(r,L"仅模拟控制",true);
    auto btns=line(r);btns.VerticalAlignment(VerticalAlignment::Bottom);
    button(btns,L"模拟占用",[this]{simulate(false);},L"\uE768");
    button(btns,L"完整自检",[this]{simulate(true);},L"\uE9D9");
    note(test,L"完整自检会采集 15 秒。请对着音箱说话，电脑录音设备选择 CABLE Output。");
}
void Desk::devicePage(StackPanel p){
    auto device=card(p,L"ADB 连接",L"\uE8CC");
    auto top=add(device,columns({-1,0}));
    auto address=put(top,stack(4),0);bind(address,L"serial",15,ink,600);bind(address,L"adb",14,soft,600);
    auto r=put(top,stack(8,true),1);
    cmd(r,L"连接",Command::Connect,{},true);cmd(r,L"断开",Command::Disconnect,L"将断开此设备的 ADB 连接。");
    cmd(r,L"测试连接",Command::Test);
    fact(device,L"设备型号",L"model");bind(device,L"system",13,soft,400,L"");
    bind(device,L"deviceNote",13,warn,400,L"");
    auto mic=card(p,L"麦克风应用",L"\uE720");
    auto pair=add(mic,columns({-1,-1}));auto a=put(pair,stack(),0),b=put(pair,stack(),1);
    fact(a,L"当前版本",L"micVersion");fact(a,L"悬浮窗",L"overlay");fact(a,L"电脑占用",L"held");
    fact(b,L"麦克风服务",L"micService");fact(b,L"采集状态",L"record");
    auto buttons=line(mic);
    cmd(buttons,L"安装 / 更新 APK",Command::InstallMic,L"",true);
    cmd(buttons,L"授权悬浮窗",Command::Overlay,L"允许 com.lx04.mic 在其他应用上层显示。");
    cmd(buttons,L"打开应用",Command::OpenMic);
    note(mic,L"APK 仅保留在源码的 android/artifacts 目录；安装前请在“设置”确认项目根目录。");
    buttons=line(mic);cmd(buttons,L"启动麦克风服务",Command::MicStart);
    cmd(buttons,L"停止麦克风服务",Command::MicStop,L"将中断当前音箱录音。");cmd(buttons,L"重启麦克风服务",Command::MicRestart,L"将中断当前音箱录音。");
    auto bottom=pairGrid(p,820);
    auto wake=card(bottom,L"原厂唤醒与权限",L"\uE72E"),display=card(bottom,L"音箱屏幕",L"\uE7F4");
    Grid::SetColumn(bottom.Children().GetAt(1).as<FrameworkElement>(),1);
    fact(wake,L"原厂唤醒",L"wake");
    buttons=line(wake);cmd(buttons,L"启动唤醒",Command::WakeStart,L"启动 mivpm 可能占用录音设备。");
    cmd(buttons,L"停止唤醒",Command::WakeStop,L"停止 mivpm 会暂停原厂语音唤醒。");cmd(buttons,L"检查 5555 防火墙",Command::Firewall);
    note(display,L"截图只在本次运行中显示。");
    buttons=line(display);button(buttons,L"截取屏幕",[this]{shot();},L"\uE722");
    cmd(buttons,L"锁屏 / 息屏",Command::SleepScreen);cmd(buttons,L"回到桌面",Command::Home);
    screen=add(p,Image());screen.MaxHeight(520);show(screen,false);
}
void Desk::aiPage(StackPanel p){
    auto main=card(p,L"核心状态",L"\uE99A");
    auto pair=add(main,columns({-1,-1}));auto a=put(pair,stack(),0),b=put(pair,stack(),1);
    fact(a,L"核心版本",L"coreVersion");fact(a,L"设置页版本",L"settingsVersion");
    fact(b,L"运行状态",L"ai");fact(b,L"配置接口",L"ping");
    auto details=bind(main,L"status",13,soft,400,options.offline?L"最近一轮   未检测\n对话记忆   未检测":L"");
    details.LineHeight(21);details.MaxLines(10);details.TextTrimming(TextTrimming::CharacterEllipsis);
    details.IsTextSelectionEnabled(true);
    auto tasks=line(main);cmd(tasks,L"启动核心",Command::AIStart,{},true);
    cmd(tasks,L"停止核心",Command::AIStop,L"停止分流服务并恢复原厂语音链路。");
    cmd(tasks,L"重载核心",Command::AIReload,L"将重新加载当前核心配置。");cmd(tasks,L"打开设置页",Command::OpenAI);
    auto speech=card(p,L"语音与播报",L"\uE720");
    voice=field(speech,L"语音文本",{},L"今天是星期几？");voice.MaxLength(200);
    auto speechActions=add(speech,columns({-1,0}));
    tasks=put(speechActions,stack(8,true),0);
    cmd(tasks,L"发送模拟语音",Command::Asr,L"指令可能触发设备操作或调用音箱配置的在线服务。",true);
    cmd(tasks,L"原厂 TTS 播报",Command::Speak,L"将在音箱上朗读输入内容。");
    cmd(tasks,L"停止播报",Command::Quiet);
    cmd(put(speechActions,stack(),1),L"清空记忆",Command::AIClearHistory,
        L"只清空多轮对话记忆，不影响提醒、配置和正在进行的播报。");
    auto bottom=pairGrid(p,820);
    auto config=card(bottom,L"核心配置",L"\uE713");
    note(config,L"仅保存选中项，可能重载或停止核心。凭据只能替换。");
    tasks=line(config);
    button(tasks,L"读取配置",[this]{
        aiValues.clear();updateEditor();
        act(L"读取配置",[](auto& ctx){return readConfig(ctx);},[this](Fields const& v){
            aiValues=v;updateEditor();
        },TaskMode::PageRead);
    },L"\uE72C",true);
    bind(tasks,L"configNote",13,muted,400,L"尚未读取");
    editor=add(config,stack(10));
    V fields;for(auto& f:schema)fields.push_back(f.label);
    aiKey=combo(editor,fields,0,290);
    aiEdit=field(editor,L"新值");aiEdit.TextWrapping(TextWrapping::Wrap);aiEdit.MaxHeight(160);
    password=add(editor,PasswordBox());password.Header(box_value(L"新凭据"));password.PasswordRevealMode(PasswordRevealMode::Hidden);
    password.MaxLength(4096);
    aiBool=toggle(editor,L"启用",false);
    bind(editor,L"fieldNote",13,muted,400,L"");
    button(editor,L"保存此项并回读",[this]{saveField();},L"\uE74E");
    aiKey.SelectionChanged([this](auto&&,auto&&){guard([this]{updateEditor();});});
    show(editor,false);
    auto update=card(bottom,L"安装与更新",L"\uE896");
    auto updateCard=bottom.Children().GetAt(1).as<FrameworkElement>();
    Grid::SetColumn(updateCard,1);updateCard.VerticalAlignment(VerticalAlignment::Top);
    note(update,L"选择本地 APK 版本，保留数据升级需签名一致。");
    note(update,L"请将项目根目录指向包含 android/artifacts 的源码目录后安装或更新 APK。");
    tasks=line(update);
    cmd(tasks,L"安装 / 更新核心",Command::InstallCore);cmd(tasks,L"安装 / 更新设置页",Command::InstallSettings);
}
void Desk::updateEditor(){
    password.Password(L"");aiEdit.Text(L"");
    show(editor,!aiValues.empty());
    set(L"configNote",aiValues.empty()?L"尚未读取":L"已读取 "+to_wstring(aiValues.size())+L" 项可识别配置");
    if(aiValues.empty()||aiKey.SelectedIndex()<0)return;
    auto& f=schema.at(aiKey.SelectedIndex());auto key=f.name;
    bool found=aiValues.contains(key);
    S current=found?aiValues.at(key):L"";
    show(password,f.type==L'p'&&found);show(aiBool,f.type==L'b'&&found);
    show(aiEdit,f.type!=L'p'&&f.type!=L'b'&&found);
    S info;
    if(!found)info=key==L"systemPrompt"?L"接口未返回可完整核对的提示词，请在音箱设置页查看或修改。":L"当前核心没有返回此字段，不可提交。";
    else if(f.type==L'p')info=current+L"。空白保留原值，管理中心不记录凭据。";
    else if(f.type==L'b')aiBool.IsOn(current==L"true");
    else{
        aiEdit.AcceptsReturn(key==L"systemPrompt");
        if(current.find(L"已隐藏")==S::npos)aiEdit.Text(current);
        if(f.type==L'i'||f.type==L'f')info=L"有效范围 "+to_wstring(f.min)+L" 至 "+to_wstring(f.max);
        if(key==L"protocol")info=L"可选 openai、magpie、anthropic、gemini";
        if(key==L"baseUrl"||key==L"mcpUrl")info=L"仅使用可信地址。更换服务地址后，设备可能向该地址发送已有凭据。";
    }
    set(L"fieldNote",info);
}
void Desk::saveField(){
    auto f=schema.at(aiKey.SelectedIndex());
    require(aiValues.contains(f.name),L"设备未返回此字段");
    S v=f.type==L'p'?S(password.Password()):f.type==L'b'?S(aiBool.IsOn()?L"true":L"false"):S(aiEdit.Text());
    password.Password(L"");
    require(!trim(v).empty(),L"没有新值，已保留原配置");
    confirm(L"更新"+f.label,L"将向 "+cfg.serial+L" 提交单项配置，可能重载或停止核心。请确认设备和服务地址可信。",
        [this,key=f.name,v]{
            jobs[int(Probe::Device)].next=0;
            act(L"更新配置",[key,v](auto& ctx){return changeConfig(ctx,key,v);},[this](auto& data){
                aiValues=data;updateEditor();status(L"设备已确认新配置");
            },TaskMode::Protected);
        });
}
void Desk::fillForm(Config const& c){
    serial.Text(c.serial);adbPath.Text(c.adb);port.Text(to_wstring(c.port));suite.Text(c.suite);
}
Config Desk::form(){
    Config c{trim(S(serial.Text())),trim(S(adbPath.Text())),trim(S(suite.Text())),integer(trim(S(port.Text())),1,65535)};
    c.validate();return c;
}
void Desk::refreshPrefs(){
    setting=true;
    try{
        login.IsOn(prefs.enabled);minimize.IsOn(prefs.minimized);trayClose.IsOn(prefs.tray);
        login.IsEnabled(!busy&&prefsKnown);trayClose.IsEnabled(!busy&&prefsKnown);minimize.IsEnabled(!busy&&prefsKnown&&prefs.enabled);
        set(L"runTarget",!prefs.enabled&&!prefs.target.empty()?L"管理中心登录项已失效，重新开启可修复。":L"");
    }catch(...){status(errorText(),true);}
    setting=false;
}
void Desk::settingsPage(StackPanel p){
    p.Spacing(12);
    auto data=stack(6);
    add(p,box(data));
    auto top=add(data,columns({-1,0}));
    auto info=put(top,stack(5),0);
    auto titleRow=line(info,9);
    add(titleRow,icon(L"\uE8B7",blue));add(titleRow,label(L"程序数据 · 便携模式",16,ink,600));
    try{
        auto path=dataDir().wstring();
        auto text=add(info,label(path,13,soft));
        text.TextWrapping(TextWrapping::NoWrap);text.TextTrimming(TextTrimming::CharacterEllipsis);
        text.IsTextSelectionEnabled(true);ToolTipService::SetToolTip(text,box_value(path));
    }catch(...){note(info,errorText(),bad);}
    auto openData=button(top,L"打开数据目录",[this]{launch(ensureDataDir().wstring());},L"\uE838",false,false);
    Grid::SetColumn(openData,1);openData.VerticalAlignment(VerticalAlignment::Center);
    note(data,L"配置、缓存和日志仅保存在程序目录的 data 文件夹。管理中心仅在开启登录自启动时写入系统 Run 项。");
    auto s=card(p,L"连接设置",L"\uE701");
    auto pair=add(s,columns({-2,-1}));
    auto a=put(pair,stack(),0),b=put(pair,stack(),1);
    serial=field(a,L"设备序列号");port=field(b,L"UDP 控制端口");
    auto folders=pairGrid(s);
    adbPath=field(put(folders,stack(),0),L"ADB 路径",{},L"留空自动查找 adb.exe");
    suite=field(put(folders,stack(),1),L"项目根目录",{},L"留空使用 LX04_SUITE_ROOT 或按程序位置推断");
    fillForm(cfg);
    note(s,L"APK 安装、“APK 目录”与“使用说明”需要项目根目录包含 android/artifacts 与 pc/artifacts。");
    auto r=line(s);
    button(r,L"保存设置",[this]{
        auto next=form();
        act(L"保存设置",[next](auto&){checkControlPort(next.port);next.save();return Fields{};},[this,next](auto&){
            options.targetReady=true;autoConnect=true;set(L"targetWarning",L"");candidate={};
            canStart=canStop=false;diagnostic.clear();occupancy.clear();serviceButtons();
            cfg=next;fillForm(next);aiValues.clear();if(editor)updateEditor();set(L"serial",cfg.serial);set(L"port",to_wstring(cfg.port));
            if(screen){show(screen,false);screen.Source(nullptr);}
            for(auto key:{L"adb",L"model",L"held",L"wake",L"overlay",L"micService",L"record",L"micVersion",L"ai",
                    L"coreVersion",L"settingsVersion",L"ping",L"bridge",L"bridgeSource",L"udp",L"peer",
                    L"monitor",L"bridgeError",L"captureOwner",L"busy",L"cable",L"bluetooth",L"default",
                    L"defaultHint"})set(key,L"待检测");
            for(auto key:{L"bridgeNote",L"deviceNote",L"status",L"system"})set(key,L"");
            invalidate();status(L"连接设置已保存");
        },TaskMode::Protected,true);
    },L"\uE74E",true);
    button(r,L"测试连接",[this]{auto c=form();act(L"测试连接",[c](Context ctx){ctx.cfg=c;return Fields{{L"result",command(ctx,Command::Test)}};},{},TaskMode::PageRead);});
    button(r,L"恢复默认值",[this]{fillForm(Config{});status(L"已填入默认值，保存后生效");});
    auto startup=card(p,L"登录自启动与托盘",L"\uE713");
    auto settings=pairGrid(startup,675);
    auto first=put(settings,columns({-1,-1}),0),second=put(settings,columns({-1,-1}),1);
    login=toggle(put(first,stack(),0),L"管理中心登录自启动",false);
    minimize=toggle(put(first,stack(),1),L"登录时收至托盘",true);
    trayClose=toggle(put(second,stack(),0),L"关闭时收至托盘",true);
    bridgeStart=toggle(put(second,stack(),1),L"桥接服务登录自启动",false);
    bind(startup,L"runTarget",13,warn,400,L"");
    bind(startup,L"linkNote",13,muted,400,L"管理中心与桥接服务的登录项相互独立。");
    for(auto& t:{login,minimize,trayClose})t.Toggled([this](auto&& sender,auto&&){
        if(setting||options.offline)return;
        guard([&]{
            bool close=sender==trayClose,trayValue=trayClose.IsOn(),on=login.IsOn(),minimized=minimize.IsOn();
            // Keep the last confirmed snapshot until the worker verifies the write.
            refreshPrefs();
            if(!prefsKnown)return;
            act(L"更新启动设置",[=](auto&){
                if(close)setCloseTray(trayValue);else setStartup(on,minimized);
                return Fields{};
            },[=,this](auto&){
                if(close)prefs.tray=trayValue;
                else{prefs.enabled=on;prefs.minimized=!on||minimized;prefs.target.clear();}
                refreshPrefs();
            },TaskMode::Protected,true);
        });
    });
    bridgeStart.Toggled([this](auto&&,auto&&){
        if(setting||options.offline)return;
        guard([this]{
            bool enable=bridgeStart.IsOn();
            // Keep the last verified value until the operation has been confirmed and read back.
            setting=true;bridgeStart.IsOn(!enable);setting=false;
            bridge(enable?Service::Link:Service::Unlink);
        });
    });
    auto paths=card(p,L"本地资源",L"\uE8B7");
    auto links=add(paths,columns({-1,0}));
    r=put(links,stack(8,true),0);
    button(r,L"项目目录",[this]{launch(cfg.root().wstring());},{},false,false);
    button(r,L"APK 目录",[this]{launch(checked(cfg.root(),L"android/artifacts").wstring());},{},false,false);
    button(r,L"使用说明",[this]{launch(checked(cfg.root(),L"README.md").wstring());},{},false,false);
    button(put(links,stack(),1),L"退出管理中心",[this]{quit();},L"\uE7E8",false,false);
}
