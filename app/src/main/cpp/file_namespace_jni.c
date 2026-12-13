#include <jni.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1U
#endif

typedef int (*rename_noreplace_fn)(int, const char *, int, const char *, unsigned int);
static rename_noreplace_fn noreplace;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm;
    (void)reserved;
    // Public bionic symbol (API 28+). Never link an API 28 import into the min26 library.
    void *libc = dlopen("libc.so", RTLD_NOW | RTLD_LOCAL);
    if (libc) noreplace = (rename_noreplace_fn)dlsym(libc, "renameat2");
    // libc stays loaded for the life of this library.
    return JNI_VERSION_1_6;
}

#define JNI_METHOD(method) Java_dev_aiharness_device_AndroidFileNamespace_##method
#define DIR_FLAGS (O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
#define STAMP_SIZE 160

static char *text(JNIEnv *env, jbyteArray bytes) {
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size == 0 || size > 4096) return NULL;
    char *s = malloc((size_t)size + 1);
    if (!s) return NULL;
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)s);
    if ((*env)->ExceptionCheck(env) || memchr(s, 0, (size_t)size)) { free(s); return NULL; }
    s[size] = 0;
    return s;
}

static int component(const char *s) {
    return s && *s && !strchr(s, '/') && strcmp(s, ".") && strcmp(s, "..");
}

// Walk every component from / with O_NOFOLLOW, retaining a real fsync-capable final FD.
static int directory(char *path) {
    if (!path || *path != '/') return -1;
    int fd = open("/", path[1] ? (O_PATH | O_DIRECTORY | O_CLOEXEC) : DIR_FLAGS);
    // Android ancestors can be traversable but not readable by an app UID. Use O_PATH for
    // intermediate components; open only the final directory with read access.
    for (char *name = path + 1; fd >= 0 && *name;) {
        char *slash = strchr(name, '/');
        if (slash) *slash = 0;
        int step = component(name) ? openat(fd, name, slash ?
                (O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) : DIR_FLAGS) : -1;
        close(fd);
        fd = step;
        if (!slash) break;
        *slash = '/';
        name = slash + 1;
        if (!*name && fd >= 0) { close(fd); return -1; }
    }
    return fd;
}

static void signature(const struct stat *st, char *out, int regular) {
    if (regular) {
        snprintf(out, STAMP_SIZE, "%ju:%ju:%jd:%jd:%ld", (uintmax_t)st->st_dev,
                 (uintmax_t)st->st_ino, (intmax_t)st->st_size,
                 (intmax_t)st->st_mtim.tv_sec, st->st_mtim.tv_nsec);
    } else {
        snprintf(out, STAMP_SIZE, "%ju:%ju", (uintmax_t)st->st_dev, (uintmax_t)st->st_ino);
    }
}

static int open_parent(char *path, const char *id) {
    int fd = directory(path);
    if (fd < 0) return -1;
    struct stat st;
    char actual[STAMP_SIZE];
    if (id && fstat(fd, &st) == 0) {
        signature(&st, actual, 0);
        if (!strcmp(id, actual)) return fd;
    }
    close(fd);
    return -1;
}

static int bound(char *path, const char *id) {
    int fd = open_parent(path, id);
    if (fd < 0) return 0;
    close(fd);
    return 1;
}

static int matches(const struct stat *st, const char *stamp) {
    char actual[STAMP_SIZE];
    if (!stamp || !S_ISREG(st->st_mode)) return 0;
    signature(st, actual, 1);
    return strcmp(actual, stamp) == 0;
}

static int at_matches(int fd, const char *name, const char *stamp) {
    struct stat st;
    return component(name) && fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) == 0 && matches(&st, stamp);
}

JNIEXPORT jboolean JNICALL JNI_METHOD(nativeAvailable)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    return noreplace != NULL;
}

JNIEXPORT jstring JNICALL JNI_METHOD(nativeParent)(JNIEnv *env, jobject self, jbyteArray pathBytes) {
    (void)self;
    char *path = text(env, pathBytes);
    int fd = directory(path);
    char id[STAMP_SIZE];
    struct stat st;
    jstring result = NULL;
    if (fd >= 0 && fstat(fd, &st) == 0) {
        signature(&st, id, 0);
        if (bound(path, id)) result = (*env)->NewStringUTF(env, id);
    }
    if (fd >= 0) close(fd);
    free(path);
    return result;
}

// Bind mounts can have the same st_dev and still refuse rename. Read the mount ID of
// each pinned FD; if procfs is unavailable or does not expose mnt_id, fail closed.
static uintmax_t mount_id(int fd) {
    char path[64], line[160];
    snprintf(path, sizeof(path), "/proc/self/fdinfo/%d", fd);
    FILE *info = fopen(path, "re");
    if (!info) return 0;
    uintmax_t id = 0;
    while (fgets(line, sizeof(line), info)) {
        if (sscanf(line, "mnt_id: %" SCNuMAX, &id) == 1) break;
    }
    fclose(info);
    return id;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(nativeSameMount)(JNIEnv *env, jobject self,
        jbyteArray p, jbyteArray i, jbyteArray q, jbyteArray j) {
    (void)self;
    char *path = text(env, p), *id = text(env, i), *other = text(env, q), *other_id = text(env, j);
    int first = open_parent(path, id), second = open_parent(other, other_id);
    uintmax_t mount = first < 0 ? 0 : mount_id(first);
    int same = mount && second >= 0 && mount == mount_id(second) && bound(path, id) && bound(other, other_id);
    if (first >= 0) close(first);
    if (second >= 0) close(second);
    free(path); free(id); free(other); free(other_id);
    return same;
}

JNIEXPORT jint JNICALL JNI_METHOD(nativeAbsent)(JNIEnv *env, jobject self, jbyteArray p, jbyteArray i, jbyteArray n) {
    (void)self;
    char *path = text(env, p), *id = text(env, i), *name = text(env, n);
    int fd = open_parent(path, id), result = -1;
    struct stat st;
    if (fd >= 0 && component(name)) {
        if (fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) == 0) result = 0;
        else if (errno == ENOENT) result = 1;
        if (!bound(path, id)) result = -1;
    }
    if (fd >= 0) close(fd);
    free(path); free(id); free(name);
    return result;
}

JNIEXPORT jstring JNICALL JNI_METHOD(nativeStamp)(JNIEnv *env, jobject self, jbyteArray p, jbyteArray i, jbyteArray n) {
    (void)self;
    char *path = text(env, p), *id = text(env, i), *name = text(env, n);
    int fd = open_parent(path, id);
    struct stat st;
    char stamp[STAMP_SIZE];
    jstring result = NULL;
    if (fd >= 0 && component(name) && fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(st.st_mode)) {
        signature(&st, stamp, 1);
        if (bound(path, id)) result = (*env)->NewStringUTF(env, stamp);
    }
    if (fd >= 0) close(fd);
    free(path); free(id); free(name);
    return result;
}

JNIEXPORT jint JNICALL JNI_METHOD(nativeOpen)(JNIEnv *env, jobject self, jbyteArray p, jbyteArray i, jbyteArray n, jbyteArray s) {
    (void)self;
    char *path = text(env, p), *id = text(env, i), *name = text(env, n), *stamp = text(env, s);
    int fd = open_parent(path, id);
    int file = fd >= 0 && at_matches(fd, name, stamp) ?
            openat(fd, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK) : -1;
    struct stat st;
    if (file >= 0 && (fstat(file, &st) != 0 || !matches(&st, stamp) || !bound(path, id))) {
        close(file);
        file = -1;
    }
    if (fd >= 0) close(fd);
    free(path); free(id); free(name); free(stamp);
    return file;
}

// These are protocol values, not errno. Only errors with a known no-op are returned as such.
enum { MOVED = 0, EXISTS = 1, NOT_MOVED = 2, UNCERTAIN = 3 };

JNIEXPORT jint JNICALL JNI_METHOD(nativeMove)(JNIEnv *env, jobject self,
        jbyteArray p, jbyteArray i, jbyteArray n, jbyteArray s, jbyteArray q, jbyteArray j, jbyteArray m) {
    (void)self;
    if (!noreplace) return NOT_MOVED;
    char *src = text(env, p), *src_id = text(env, i), *name = text(env, n), *stamp = text(env, s);
    char *dst = text(env, q), *dst_id = text(env, j), *new_name = text(env, m);
    int from = open_parent(src, src_id), to = open_parent(dst, dst_id);
    int result = NOT_MOVED;
    struct stat a, b, pinned;
    int file = from >= 0 && at_matches(from, name, stamp) ? openat(from, name, O_PATH | O_NOFOLLOW | O_CLOEXEC) : -1;
    if (file >= 0 && fstat(file, &pinned) == 0 && matches(&pinned, stamp) && from >= 0 && to >= 0 && component(new_name) && fstat(from, &a) == 0 && fstat(to, &b) == 0 &&
        a.st_dev == b.st_dev && bound(src, src_id) && bound(dst, dst_id) && at_matches(from, name, stamp)) {
        // This is NOT an atomic compare-and-rename of the source; validate the installed inode too.
        if (noreplace(from, name, to, new_name, RENAME_NOREPLACE) == 0) {
            struct stat left;
            int gone = fstatat(from, name, &left, AT_SYMLINK_NOFOLLOW) < 0 && errno == ENOENT;
            result = gone && at_matches(to, new_name, stamp) && bound(src, src_id) && bound(dst, dst_id) ? MOVED : UNCERTAIN;
        } else {
            switch (errno) {
                case EEXIST: result = EXISTS; break;
                case EXDEV: case ENOSYS: case EINVAL: case EOPNOTSUPP: case EACCES: case EPERM:
                    result = NOT_MOVED; break;
                default: result = UNCERTAIN; break;
            }
        }
    }
    if (file >= 0) close(file);
    if (from >= 0) close(from);
    if (to >= 0) close(to);
    free(src); free(src_id); free(name); free(stamp); free(dst); free(dst_id); free(new_name);
    return result;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(nativeSync)(JNIEnv *env, jobject self, jbyteArray p, jbyteArray i) {
    (void)self;
    char *path = text(env, p), *id = text(env, i);
    int fd = open_parent(path, id);
    int ok = fd >= 0 && fsync(fd) == 0 && bound(path, id);
    if (fd >= 0) close(fd);
    free(path); free(id);
    return ok;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(nativeRemove)(JNIEnv *env, jobject self, jbyteArray p, jbyteArray i, jbyteArray n, jbyteArray s) {
    (void)self;
    char *path = text(env, p), *id = text(env, i), *name = text(env, n), *stamp = text(env, s);
    int fd = open_parent(path, id);
    struct stat st;
    int ok = fd >= 0 && at_matches(fd, name, stamp) && bound(path, id) && unlinkat(fd, name, 0) == 0 &&
            fstatat(fd, name, &st, AT_SYMLINK_NOFOLLOW) < 0 && errno == ENOENT && bound(path, id);
    if (fd >= 0) close(fd);
    free(path); free(id); free(name); free(stamp);
    return ok;
}
