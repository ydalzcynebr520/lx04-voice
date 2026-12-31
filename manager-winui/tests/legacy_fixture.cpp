// Private legacy stand-in. No audio, network, registry or startup folder access.
#include <windows.h>
int wmain(int argc,wchar_t**){
    if(argc!=1)return 2;
    HANDLE lock=CreateMutexW(nullptr,FALSE,L"Local\\LX04ManagerFixtureDaemon");
    if(!lock)return 3;
    Sleep(30000);
    CloseHandle(lock);
    return 0;
}
