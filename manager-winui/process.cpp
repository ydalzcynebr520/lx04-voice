#include "core.h"
namespace lx {
namespace {
struct Pipe {
    Handle read,write;
    explicit Pipe(bool input){
        SECURITY_ATTRIBUTES sa{sizeof sa,nullptr,TRUE};
        check(CreatePipe(read.put(),write.put(),&sa,65536));
        check(SetHandleInformation(input?write.get():read.get(),HANDLE_FLAG_INHERIT,0));
    }
};
struct Attributes {
    std::vector<BYTE> storage;
    LPPROC_THREAD_ATTRIBUTE_LIST list;
    Attributes(){
        SIZE_T n=0;
        InitializeProcThreadAttributeList(nullptr,1,0,&n);
        storage.resize(n);
        list=reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(storage.data());
        check(InitializeProcThreadAttributeList(list,1,0,&n));
    }
    ~Attributes(){DeleteProcThreadAttributeList(list);}
};
}
Output run(Context const& ctx,Path const& exe,V const& args,int timeoutMs,std::string input,bool stream){
    ctx.test();
    S line=quote(exe.wstring());
    for(auto const& a:args)line+=L" "+quote(a);
    Pipe out(false),err(false),in(true);
    // Supply a complete bounded script, then EOF. Keys never enter the PC command line.
    require(input.size()<60000,L"提交内容过长");
    if(!input.empty()){
        DWORD written=0;
        BOOL ok=WriteFile(in.write.get(),input.data(),(DWORD)input.size(),&written,nullptr);
        SecureZeroMemory(input.data(),input.size());
        check(ok && written==input.size());
    }
    in.write.close();
    Attributes attrs;
    HANDLE inherit[]={out.write.get(),err.write.get(),in.read.get()};
    check(UpdateProcThreadAttribute(attrs.list,0,PROC_THREAD_ATTRIBUTE_HANDLE_LIST,inherit,sizeof inherit,nullptr,nullptr));
    STARTUPINFOEXW si{};si.StartupInfo.cb=sizeof si;
    si.StartupInfo.dwFlags=STARTF_USESTDHANDLES;si.lpAttributeList=attrs.list;
    si.StartupInfo.hStdInput=in.read.get();si.StartupInfo.hStdOutput=out.write.get();si.StartupInfo.hStdError=err.write.get();
    PROCESS_INFORMATION pi{};
    check(CreateProcessW(exe.c_str(),line.data(),nullptr,nullptr,TRUE,CREATE_NO_WINDOW|EXTENDED_STARTUPINFO_PRESENT,
                         nullptr,exe.parent_path().c_str(),&si.StartupInfo,&pi));
    Handle proc{pi.hProcess},thread{pi.hThread};
    out.write.close();err.write.close();in.read.close();
    Output result{};
    auto until=GetTickCount64()+timeoutMs;
    auto drain=[&](Handle const& pipe,std::string& to){
        DWORD bytes=0;
        if(!PeekNamedPipe(pipe.get(),nullptr,0,nullptr,&bytes,nullptr)){
            if(GetLastError()==ERROR_BROKEN_PIPE)return false;
            winrt::throw_last_error();
        }
        if(!bytes)return false;
        char buf[16384];DWORD n=0;
        check(ReadFile(pipe.get(),buf,std::min<DWORD>(bytes,sizeof buf),&n,nullptr));
        require(to.size()+n<=16*1024*1024,L"子进程输出超出限制");
        to.append(buf,n);
        if(stream)ctx.progress(redact(trim(decode({buf,n}))).substr(0,600));
        return n!=0;
    };
    try{
        while(true){
            ctx.test();
            require(GetTickCount64()<until,L"请求超时（"+to_wstring(timeoutMs/1000)+L" 秒）");
            bool busy=drain(out.read,result.bytes);
            busy=drain(err.read,result.err)||busy;
            DWORD state=WaitForSingleObject(proc.get(),busy?0:16);
            if(state==WAIT_FAILED)winrt::throw_last_error();
            if(state==WAIT_OBJECT_0 && !busy){
                if(drain(out.read,result.bytes)||drain(err.read,result.err))continue;
                break;
            }
        }
        check(GetExitCodeProcess(proc.get(),&result.code));
    }catch(...){
        TerminateProcess(proc.get(),ERROR_CANCELLED);WaitForSingleObject(proc.get(),900);
        if(stream)fail(errorText()+L"。已结束本机安装客户端，请在设备核实结果。");
        throw;
    }
    return result;
}
}
