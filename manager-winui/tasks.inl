void Desk::guard(Action const& fn) noexcept {
    try{fn();}catch(...){try{status(errorText(),true);}catch(...){}}
}
void Desk::post(Action fn) noexcept {
    try{queue.TryEnqueue([this,fn=std::move(fn)]{if(!closing)guard(fn);});}
    catch(...){/* The dispatcher can be shutting down while a cancelled probe finishes. */}
}
void Desk::status(S text,bool error,bool record){
    if(text.empty())return;
    if(record){
        history=L"["+stamp()+L"]   "+text+L"\n"+history;
        if(history.size()>48000)history.resize(48000);
    }
    auto brief=text.substr(0,text.find_first_of(L"\r\n"));
    if(feedback.Text()!=brief){feedback.Text(brief);fade(feedback,0.4);}feedback.Foreground(paint(error?bad:soft));
    ToolTipService::SetToolTip(feedback,box_value(text.substr(0,700)));
    if(hidden&&record)bubble(brief);
}
void Desk::launch(S path){
    if(path!=L"ms-settings:sound")require(fs::exists(path),L"未找到指定文件或目录");
    auto result=(INT_PTR)ShellExecuteW(hwnd,L"open",path.c_str(),nullptr,nullptr,SW_SHOWNORMAL);
    require(result>32,L"打开失败，请检查文件关联");
}
void Desk::confirm(S heading,S detail,Action fn){
    if(busy||confirming){status(L"已有操作正在处理，请稍候",true);return;}
    confirming=true;
    try{
        if(hidden)restore();
        ContentDialog dialog;
        dialog.XamlRoot(root.XamlRoot());dialog.RequestedTheme(ElementTheme::Dark);
        dialog.Title(box_value(heading));dialog.Content(box_value(detail));dialog.PrimaryButtonText(L"确认");dialog.CloseButtonText(L"取消");
        dialog.DefaultButton(ContentDialogButton::Close);
        dialog.Closed([this,fn](auto&&,ContentDialogClosedEventArgs const& a){
            confirming=false;if(a.Result()==ContentDialogResult::Primary)guard(fn);
        });
        dialog.ShowAsync();
    }catch(...){confirming=false;throw;}
}
void Desk::dialog(S heading,S detail){
    if(confirming)return;
    if(hidden){bubble(heading);return;}
    ContentDialog dialog;dialog.XamlRoot(root.XamlRoot());dialog.RequestedTheme(ElementTheme::Dark);
    dialog.Title(box_value(heading));dialog.CloseButtonText(L"关闭");
    ScrollViewer scroll;scroll.MaxHeight(425);scroll.MinWidth(365);
    auto text=label(detail,14,soft);text.IsTextSelectionEnabled(true);text.LineHeight(23);
    scroll.Content(text);dialog.Content(scroll);
    confirming=true;
    dialog.Closed([this](auto&&,auto&&){confirming=false;});
    try{dialog.ShowAsync();}catch(...){confirming=false;throw;}
}
void Desk::serviceButtons(){
    if(!startService)return;
    bool allow=!busy&&!options.offline;
    startService.IsEnabled(allow&&canStart&&options.targetReady);
    stopService.IsEnabled(allow&&canStop);
    restartService.IsEnabled(allow&&canStop&&options.targetReady);
    copyReport.IsEnabled(allow&&!diagnostic.empty());
}
void Desk::copyDiagnostic(){
    require(!diagnostic.empty(),L"请先检查服务");
    S text=diagnostic+L"\nWindows 录音    "+(occupancy.empty()?L"未知":occupancy);
    size_t bytes=(text.size()+1)*sizeof(wchar_t);
    struct Block {HGLOBAL h; ~Block(){if(h)GlobalFree(h);}} block{GlobalAlloc(GMEM_MOVEABLE,bytes)};
    require(block.h!=nullptr,L"无法分配剪贴板内存");
    auto dest=GlobalLock(block.h);require(dest!=nullptr,L"无法写入诊断");
    memcpy(dest,text.c_str(),bytes);GlobalUnlock(block.h);
    require(OpenClipboard(hwnd),L"剪贴板正忙，请稍后重试");
    struct Close {~Close(){CloseClipboard();}} close;
    require(EmptyClipboard()&&SetClipboardData(CF_UNICODETEXT,block.h),L"复制失败，请重试");
    block.h=nullptr;
    status(L"已复制服务与录音状态，已排除地址、进程标识、路径和日志原文");
}
void Desk::lock(bool on){
    busy=on;
    for(auto& b:locked)b.IsEnabled(!on&&(!options.offline||options.smoke));
    serviceButtons();
    if(login){
        login.IsEnabled(!on&&prefsKnown);trayClose.IsEnabled(!on&&prefsKnown);minimize.IsEnabled(!on&&prefsKnown&&prefs.enabled);
        bridgeStart.IsEnabled(!on&&linkKnown);
    }
    ring.IsActive(on);show(ring,on);show(cancelButton,on&&canCancel);
    if(on)fade(ring);
}
bool Desk::visible() const{
    return !closing&&!hidden&&IsWindowVisible(hwnd)&&!IsIconic(hwnd);
}
void Desk::invalidate(bool reset){
    ++epoch;
    if(busy&&pageRead)jobs[user].cancel->stop=true;
    for(int i=0;i<user;i++){
        auto& job=jobs[i];
        if(reset||job.running)job.next=0;
        if(job.running)job.cancel->stop=true;
    }
    refreshing=false;
    if(!closing&&refreshRing){refreshRing.IsActive(false);show(refreshRing,false);}
}
void Desk::work(int id,Context ctx,Work task,Callback then,S caption){
    auto& job=jobs[id];if(job.thread.joinable())job.thread.join();
    job.cancel=ctx.cancel;
    auto generation=epoch;
    job.thread=std::thread([=,this]() mutable {
        Fields result;S error;
        try{
            init_apartment(apartment_type::multi_threaded);
            struct Cleanup{~Cleanup(){uninit_apartment();}} cleanup;
            result=task(ctx);
        }catch(...){error=errorText();}
        post([this,id,generation,then,caption,result=std::move(result),error]{
            auto& slot=jobs[id];slot.running=false;
            if(id!=user){
                if(generation!=epoch||!visible()||busy){schedule();return;}
                auto delay=interval(active,Probe(id));
                slot.next=delay==UINT64_MAX?delay:GetTickCount64()+delay;
                guard([&]{onProbe(Probe(id),error.empty()?result:Fields{{L"error",error}});});
                schedule();return;
            }
            lock(false);
            if(pageRead&&(generation!=epoch||!visible())){
                status(caption+L"已取消",false,false);refresh();return;
            }
            guard([&]{
                if(!error.empty())status(caption+L"失败 · "+error,true);
                else{
                    if(result.contains(L"result"))status(result.at(L"result"));
                    else if(!result.contains(L"bridge")&&!result.contains(L"udp"))status(caption+L"完成");
                    if(then)then(result);
                }
            });
            // Keep results returned by the command. Other completed probes keep their deadlines.
            if(generation==epoch&&visible()){
                for(auto [probe,key]:{std::pair{Probe::Bridge,L"bridge"},std::pair{Probe::Network,L"udp"}})
                    if(result.contains(key))jobs[int(probe)].next=GetTickCount64()+interval(active,probe);
                if(result.contains(L"linked"))jobs[int(Probe::Login)].next=UINT64_MAX;
            }
            refresh();
        });
    });
    job.running=true;
}
void Desk::act(S caption,Work task,Callback then,TaskMode mode,bool localOnly){
    if(options.offline){status(L"离线预览不会执行操作");return;}
    if(!options.targetReady&&!localOnly){status(L"设备操作已暂停，请在设置中核对并保存连接",true);return;}
    if(busy||confirming){status(L"任务正在执行，请稍候",true);return;}
    invalidate(false);canCancel=mode!=TaskMode::Protected;pageRead=mode==TaskMode::PageRead;
    lock(true);schedule();status(caption+L"…");
    try{
        Context ctx{cfg};
        ctx.progress=[this](S msg){post([this,msg]{if(busy)status(msg);});};
        ctx.protect=[this]{post([this]{canCancel=false;show(cancelButton,false);});};
        work(user,ctx,task,then,caption);
    }catch(...){lock(false);schedule();throw;}
}
void Desk::poll(Probe probe){
    Work task;
    switch(probe){
    case Probe::Bridge: task=[](auto& c){return service(c,Service::Status);};break;
    case Probe::Network: task=[](auto& c){return udp(c,3);};break;
    case Probe::Sound: task=[](auto&){return endpoints();};break;
    case Probe::Device: task=[page=active](auto& c){return device(c,page);};break;
    case Probe::Login: task=[](auto& c){return bridgeLogin(c.cfg);};break;
    case Probe::Preferences: task=[](auto&){
        auto p=startup();
        return Fields{{L"target",p.target},{L"enabled",p.enabled?L"1":L"0"},
                      {L"minimized",p.minimized?L"1":L"0"},{L"tray",p.tray?L"1":L"0"}};
    };break;
    default: return;
    }
    Context ctx{cfg};
    if(probe==Probe::Device)ctx.autoReconnect=autoConnect;
    work(int(probe),ctx,task);
}
void Desk::onProbe(Probe probe,Fields const& result){
    bool failed=result.contains(L"error");
    S reason=failed?result.at(L"error"):L"";
    if(probe==Probe::Bridge){
        canStart=!failed&&result.at(L"canStart")==L"1";
        canStop=!failed&&result.at(L"canStop")==L"1";
        diagnostic=failed?L"":result.at(L"diagnostic");
        serviceButtons();
    }
    if(probe==Probe::Sound){
        occupancy=failed?L"未知":result.at(L"busy");
        if(occupancy!=L"占用中"&&occupancy!=L"空闲")occupancy=L"未知";
    }
    if(probe==Probe::Preferences){
        prefsKnown=!failed;
        if(failed)status(L"无法读取启动设置 · "+reason,true);
        else prefs={result.at(L"enabled")==L"1",result.at(L"minimized")==L"1",result.at(L"tray")==L"1",result.at(L"target")};
        refreshPrefs();
    }else if(probe==Probe::Login){
        linkKnown=!failed;
        if(!failed){
            setting=true;bridgeStart.IsOn(result.at(L"linked")==L"1");setting=false;
            auto note=result.at(L"linkNote");reason=note.substr(0,note.find(L'\n'));
        }
        bridgeStart.IsEnabled(!busy&&linkKnown);set(L"linkNote",reason);
    }else if(!failed){
        if(probe==Probe::Device)set(L"deviceNote",L"");
        if(probe==Probe::Network)
            candidate=result.at(L"peer")==L"无应答"?ControlTarget{}:ControlTarget{result.at(L"peer"),cfg.port};
        apply(result);
        if(probe==Probe::Sound)set(L"defaultHint",captureHint(result.at(L"default")));
    }else switch(probe){
    case Probe::Bridge:
        set(L"bridge",L"不可用");set(L"bridgeSource",L"未知");set(L"bridgeNote",reason);
        set(L"monitor",L"监听未确认");set(L"bridgeError",L"未知");break;
    case Probe::Network: candidate={};set(L"udp",L"不可用");set(L"peer",reason);break;
    case Probe::Sound:
        set(L"default",reason);for(auto k:{L"busy",L"cable",L"bluetooth",L"captureOwner",L"defaultHint"})set(k,L"未知");
        break;
    case Probe::Device:
        for(auto k:{L"model",L"held",L"wake",L"overlay",L"micService",L"record",L"micVersion",L"coreVersion",L"settingsVersion"})set(k,L"未知");
        set(L"adb",L"未连接");set(L"system",L"");set(L"deviceNote",reason);set(L"status",reason);
        set(L"ping",L"未连接");set(L"ai",L"不可用");break;
    default: break;
    }
    if(active!=Page::Settings)clockLabel.Text(L"更新于 "+stamp());
}
// One non-repeating timer covers the nearest deadline and Explorer recovery.
// While workers run, their completions will schedule the next wake-up.
void Desk::schedule(){
    if(closing||options.smoke)return;
    timer.Stop();
    auto now=GetTickCount64();
    ULONGLONG next=!tray&&trayAttempts<12?now+800:UINT64_MAX;
    bool pending=false;
    if(!options.offline&&visible()&&!busy){
        for(int i=0;i<user;++i){
            if(!interval(active,Probe(i),options.targetReady))continue;
            auto& job=jobs[i];
            if(!job.running)next=std::min(next,job.next);
            if(job.running||!job.next)pending=true;
        }
    }
    if(refreshing&&!pending){
        refreshing=false;refreshRing.IsActive(false);show(refreshRing,false);fade(clockLabel);
    }
    if(next==UINT64_MAX)return;
    timer.Interval(std::chrono::milliseconds(next>now?next-now:1));timer.Start();
}
void Desk::refresh(bool force){
    if(options.smoke)return;
    if(force)invalidate();
    if(!options.offline&&visible()){
        if(force){
            if(active==Page::Audio){
                canStart=canStop=false;diagnostic.clear();occupancy.clear();serviceButtons();
            }
            if(active==Page::Settings){
                linkKnown=false;bridgeStart.IsEnabled(false);prefsKnown=false;refreshPrefs();
                clockLabel.Text(L"本机配置");
            }else clockLabel.Text(L"正在刷新");
            refreshing=!busy;refreshRing.IsActive(refreshing);show(refreshRing,refreshing);
        }
        if(!busy){
            auto now=GetTickCount64();
            for(int i=0;i<user;++i)
                if(interval(active,Probe(i),options.targetReady)&&!jobs[i].running&&jobs[i].next<=now)poll(Probe(i));
        }
    }
    schedule();
}
void Desk::logs(bool errors){
    S heading=errors?L"最近错误":L"桥接日志 · 最近 100 行";
    act(L"读取"+heading,[errors](auto& ctx){
        auto file=checked(bridgeLogs(ctx.cfg),errors?L"last-error.txt":L"lx04-mic.log");
        return Fields{{L"log",tail(file,errors?20:100)}};
    },[this,heading](auto& data){
        if(active==Page::Audio&&visible())dialog(heading,data.at(L"log").empty()?L"暂无记录":data.at(L"log"));
    },TaskMode::PageRead,true);
}
void Desk::bridge(Service op){
    static const V actions={L"检查服务",L"启动服务",L"停止服务",L"重启服务",L"更新部署",L"开启桥接服务登录自启动",L"关闭桥接服务登录自启动"};
    auto name=actions.at(int(op));
    auto run=[this,op,name]{
        jobs[int(Probe::Bridge)].next=0;
        if(op==Service::Start||op==Service::Restart||op==Service::Stop||op==Service::Deploy){
            canStart=canStop=false;diagnostic.clear();serviceButtons();
        }
        if(op==Service::Link||op==Service::Unlink||op==Service::Deploy)jobs[int(Probe::Login)].next=0;
        act(name,[op](auto& c){return service(c,op);},[this,name,op](auto& data){
            if(data.contains(L"linked")){
                if(visible()&&active==Page::Settings)onProbe(Probe::Login,data);
                return;
            }
            bool expected=op==Service::Stop?data.at(L"bridge")==L"已停止"||data.at(L"bridge")==L"未部署":
                op==Service::Check||data.at(L"bridge")==L"运行中";
            status(name+L" · "+data.at(L"bridge")+L" · "+data.at(L"bridgeNote"),!expected);
            if(visible()&&interval(active,Probe::Bridge))onProbe(Probe::Bridge,data);
            if(op==Service::Check&&visible())dialog(L"桥接服务检查",data.at(L"bridge")+L" · "+data.at(L"bridgeNote")+L"\n\n"+data.at(L"bridgeInfo"));
        },op==Service::Check&&visible()?TaskMode::PageRead:TaskMode::Protected,
          op==Service::Check||op==Service::Unlink||op==Service::Stop);
    };
    if(op==Service::Check){run();return;}
    S detail=L"将停止当前会话中的桥接服务，可能中断录音。其他路径的进程需手动核对。";
    if(op==Service::Start)detail=L"已正常运行的服务会保持不变。如有重复实例，将清理后启动，可能中断录音。";
    if(op==Service::Deploy)detail=L"将校验并更新桥接服务，同步已有登录项。更新可能中断录音，版本和端口一致时保留健康实例。请确认来源可信。\n"+cfg.root().wstring();
    if(op==Service::Link)detail=L"将为当前用户创建或更新 LX04 Mic.lnk，指向安装版桥接服务。";
    if(op==Service::Unlink)detail=L"将删除当前用户的 LX04 Mic.lnk。正在运行的服务和管理中心登录项保持不变。";
    confirm(name,detail,run);
}
void Desk::control(int op){
    S name=op==1?L"开启麦克风":op==2?L"关闭麦克风":L"PING";
    auto target=candidate;
    auto run=[this,op,name,target]{
        jobs[int(Probe::Network)].next=0;
        if(op!=3)jobs[int(Probe::Device)].next=0;
        act(name,[op,target](auto& ctx){
            if(op==3)return udp(ctx,op);
            require(scan().roots.empty(),L"桥接服务运行中，请先停止服务再手动切换");
            auto update=bridgeUpdate();
            MicLease lease;
            require(scan().roots.empty(),L"检测到并发启动的桥接，已取消切换");
            return udp(ctx,op,target);
        },[this,name](auto& data){
            if(visible()&&interval(active,Probe::Network))onProbe(Probe::Network,data);
            bool ok=data.at(L"udp")==L"已连接";
            status(name+(ok?L" 已收到认证应答 · "+data.at(L"peer"):L" 未收到认证应答，请检查音箱和端口"),!ok);
        },op==3?TaskMode::PageRead:TaskMode::Protected);
    };
    if(op==3){run();return;}
    require(target.port==cfg.port && !target.address.empty(),L"请先 PING 并核对应答地址，再手动切换麦克风");
    confirm(name,L"目标音箱    "+target.address+L":"+to_wstring(target.port)+
        L"\n仅向此地址发送开关指令，可能影响正在使用的麦克风和原厂唤醒。",run);
}
void Desk::simulate(bool full){
    auto secondsValue=seconds.SelectedIndex()+3;bool audio=!noSound.IsOn();
    S caption=full?L"完整自检":L"模拟占用";
    confirm(caption,L"开始前将关闭正在运行的桥接，任务结束后需手动启动。"+
        S(full||audio?L"测试会将音箱麦克风音频输出到 CABLE Input。":L"本次只发送 MIC_ON 和 MIC_OFF。"),
        [=,this]{
            for(int i=0;i<user;i++)jobs[i].next=0;
            // audioJob may stop the daemon even if testing fails or is cancelled.
            canStart=canStop=false;diagnostic.clear();occupancy.clear();serviceButtons();
            act(caption,[=](auto& c){return Fields{{L"result",audioJob(c,secondsValue,audio,full)}};});
        });
}
void Desk::deviceAction(Command op,S name,S warning){
    if(op>=Command::InstallMic && op<=Command::InstallSettings){
        auto choices=std::make_shared<V>();
        act(L"查找安装包",[op,choices](Context const& c){
            *choices=apkChoices(c.cfg,op);return Fields{};
        },[this,choices,name,op](Fields const&){
            auto content=stack(14);
            note(content,L"目标设备    "+cfg.serial+L"\n仅安装可信来源的 APK。保留数据升级需要签名与已安装版本一致。",soft);
            auto selected=combo(content,*choices,0,365);
            ContentDialog d;d.XamlRoot(root.XamlRoot());d.RequestedTheme(ElementTheme::Dark);
            d.Title(box_value(name));d.Content(content);d.PrimaryButtonText(L"安装");d.CloseButtonText(L"取消");
            d.DefaultButton(ContentDialogButton::Close);
            d.Closed([this,choices,name,op,selected](auto&&,ContentDialogClosedEventArgs const& e){
                confirming=false;
                if(e.Result()!=ContentDialogResult::Primary)return;
                guard([&]{
                    auto file=choices->at(selected.SelectedIndex());
                    jobs[int(Probe::Device)].next=0;
                    act(name,[op,file](auto& c){return Fields{{L"result",command(c,op,file)}};},
                        [this,op](auto&){if(op==Command::InstallCore){aiValues.clear();if(editor)updateEditor();}});
                });
            });
            confirming=true;try{d.ShowAsync();}catch(...){confirming=false;throw;}
        },TaskMode::PageRead);
        return;
    }
    S input=op==Command::Asr||op==Command::Speak?S(voice.Text()):S();
    auto run=[=,this]{
        if(op!=Command::Test&&op!=Command::Firewall)jobs[int(Probe::Device)].next=0;
        act(name,[=](auto& c){
            auto out=command(c,op,input);
            return Fields{{op==Command::Firewall?L"rules":L"result",out}};
        },[this,op](auto& data){
            if(op==Command::Firewall&&active==Page::Device&&visible())dialog(L"5555 防火墙规则",data.at(L"rules"));
            if(op==Command::Disconnect || op==Command::Connect){
                autoConnect=op==Command::Connect;
                aiValues.clear();if(editor)updateEditor();
            }
        },op==Command::Firewall||op==Command::Test?TaskMode::PageRead:TaskMode::Cancellable);
    };
    if(warning.empty())run();else confirm(name,warning+L"\n目标设备    "+cfg.serial,run);
}
void Desk::shot(){
    auto bytes=std::make_shared<std::string>();
    act(L"获取设备截图",[bytes](auto& ctx){*bytes=screenshot(ctx);return Fields{};},[this,bytes](auto&){
        if(!visible()||active!=Page::Device)return;
        InMemoryRandomAccessStream stream;
        DataWriter writer(stream);writer.WriteBytes(array_view<uint8_t const>((uint8_t*)bytes->data(),(uint8_t*)bytes->data()+bytes->size()));
        // Flush the memory stream asynchronously before decoding.
        auto load=[](Desk* self,InMemoryRandomAccessStream stream,DataWriter writer,unsigned generation)->fire_and_forget{
            try{
                co_await writer.StoreAsync();writer.DetachStream();stream.Seek(0);
                BitmapImage image;co_await image.SetSourceAsync(stream);
                if(self->epoch==generation&&self->visible()&&self->active==Page::Device){
                    self->screen.Source(image);show(self->screen,true);
                }
            }catch(...){if(!self->closing)self->status(L"截图解码失败",true);}
        };
        load(this,stream,writer,epoch);
    },TaskMode::PageRead);
}
