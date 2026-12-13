#define _GNU_SOURCE
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <link.h>

struct iterate_context {int (*callback)(struct dl_phdr_info*,size_t,void*);void *data;};
static int logical_phdr(struct dl_phdr_info *info,size_t size,void *raw){
 struct iterate_context *ctx=raw;struct dl_phdr_info copy=*info;char path[4096];
 if(info->dlpi_name && strstr(info->dlpi_name,"/libjvm.so") && getenv("JAVA_HOME")){
  snprintf(path,sizeof(path),"%s/lib/server/libjvm.so",getenv("JAVA_HOME"));copy.dlpi_name=path;
 }
 return ctx->callback(&copy,size,ctx->data);
}
int dl_iterate_phdr(int(*callback)(struct dl_phdr_info*,size_t,void*),void *data){
 int(*original)(int(*)(struct dl_phdr_info*,size_t,void*),void*)=dlsym(RTLD_NEXT,"dl_iterate_phdr");
 struct iterate_context ctx={callback,data};return original(logical_phdr,&ctx);
}

// Separate HotSpot process. Runtime native files are OS-installed in nativeLibraryDir;
// java.home contains only assets and symlinks to those immutable installed ELF files.
// HotSpot's Android port derives java.home from dladdr(libjvm), while Android
// installs libraries flat. Report the logical runtime symlink for this library only.
int dladdr(const void *address,Dl_info *info){
 static int (*original)(const void*,Dl_info*)=0;
 if(!original)original=(int(*)(const void*,Dl_info*))dlsym(RTLD_NEXT,"dladdr");
 int result=original?original(address,info):0;
 if(result && info->dli_fname && strstr(info->dli_fname,"/libjvm.so")){
  static char logical[4096];const char *home=getenv("JAVA_HOME");
  if(home){snprintf(logical,sizeof(logical),"%s/lib/server/libjvm.so",home);info->dli_fname=logical;}
 }
 return result;
}

int main(int argc,char **argv){
 if(argc<4){fprintf(stderr,"Usage: libaihjava.so JAVA_HOME CLASSPATH MAIN [args...]\n");return 64;}
 const char *home=argv[1];char path[4096];snprintf(path,sizeof(path),"%s/lib/server/libjvm.so",home);
 void *handle=dlopen(path,RTLD_NOW|RTLD_GLOBAL);if(!handle){fprintf(stderr,"JVM_LOAD: %s\n",dlerror());return 70;}
 jint (*create)(JavaVM**,void**,void*)=(jint(*)(JavaVM**,void**,void*))dlsym(handle,"JNI_CreateJavaVM");if(!create)return 70;
 char home_opt[4096],class_opt[16384],tmp_opt[4096];snprintf(home_opt,sizeof(home_opt),"-Djava.home=%s",home);snprintf(class_opt,sizeof(class_opt),"-Djava.class.path=%s",argv[2]);snprintf(tmp_opt,sizeof(tmp_opt),"-Djava.io.tmpdir=%s",getenv("TMPDIR")?getenv("TMPDIR"):"/data/local/tmp");
 JavaVMOption opts[]={{home_opt,0},{class_opt,0},{tmp_opt,0},{"-Dsun.java.launcher.is_altjvm=true",0},{"-Dsun.java.launcher=SUN_STANDARD",0},{"-Xmx512m",0},{"-XX:ActiveProcessorCount=2",0},{"-Djava.awt.headless=true",0},{"--add-modules=java.se,jdk.compiler,jdk.jartool,jdk.crypto.ec,jdk.unsupported",0},{"-XX:-UsePerfData",0}};
 JavaVMInitArgs args={JNI_VERSION_1_8,sizeof(opts)/sizeof(opts[0]),opts,JNI_FALSE};JavaVM *vm=0;JNIEnv *env=0;
 int rc=create(&vm,(void**)&env,&args);if(rc!=JNI_OK){fprintf(stderr,"JVM_CREATE: %d\n",rc);return 70;}
 char *name=strdup(argv[3]);for(char*p=name;*p;p++)if(*p=='.')*p='/';jclass cls=(*env)->FindClass(env,name);free(name);
 if(!cls){(*env)->ExceptionDescribe(env);return 1;}jmethodID main=(*env)->GetStaticMethodID(env,cls,"main","([Ljava/lang/String;)V");if(!main){(*env)->ExceptionDescribe(env);return 1;}
 jclass str=(*env)->FindClass(env,"java/lang/String");jobjectArray values=(*env)->NewObjectArray(env,argc-4,str,0);
 for(int i=4;i<argc;i++){jstring value=(*env)->NewStringUTF(env,argv[i]);(*env)->SetObjectArrayElement(env,values,i-4,value);(*env)->DeleteLocalRef(env,value);}
 (*env)->CallStaticVoidMethod(env,cls,main,values);int failed=(*env)->ExceptionCheck(env);if(failed)(*env)->ExceptionDescribe(env);
 (*vm)->DestroyJavaVM(vm);return failed?1:0;
}
