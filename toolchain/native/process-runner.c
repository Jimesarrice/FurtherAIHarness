#include <unistd.h>
#include <signal.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <stdlib.h>
#include <stdio.h>
#include <time.h>
#include <errno.h>
static volatile sig_atomic_t child_pid=-1;
static void stop(int sig){if(child_pid>0){kill(-child_pid,SIGKILL);kill(child_pid,SIGKILL);}_exit(128+sig);}
int main(int argc,char **argv){
 if(argc<3)return 64;int timeout=atoi(argv[1]);if(timeout<1||timeout>600)return 64;
 signal(SIGTERM,stop);signal(SIGINT,stop);signal(SIGHUP,stop);
 pid_t child=fork();if(child<0)return 70;
 if(!child){setsid();prctl(PR_SET_PDEATHSIG,SIGKILL);execv(argv[2],argv+2);perror("build exec");_exit(70);}
 child_pid=child;struct timespec start,now,pause={0,100000000};clock_gettime(CLOCK_MONOTONIC,&start);int status;
 while(1){pid_t r=waitpid(child,&status,WNOHANG);if(r==child)break;if(r<0 && errno!=EINTR)return 70;clock_gettime(CLOCK_MONOTONIC,&now);if(now.tv_sec-start.tv_sec>=timeout){kill(-child,SIGKILL);kill(child,SIGKILL);waitpid(child,&status,0);fprintf(stderr,"BUILD_TIMEOUT\n");return 124;}nanosleep(&pause,0);}
 kill(-child,SIGKILL);return WIFEXITED(status)?WEXITSTATUS(status):128+WTERMSIG(status);
}
