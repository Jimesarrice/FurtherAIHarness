#include <unistd.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
int main(int argc,char **argv){
 char path[4096];ssize_t n=readlink("/proc/self/exe",path,sizeof(path)-1);if(n<0)return 70;path[n]=0;char *end=strrchr(path,'/');if(!end)return 70;strcpy(end+1,"libaihbbexec.so");argv[0]="busybox";execv(path,argv);perror("busybox exec");return 70;
}
