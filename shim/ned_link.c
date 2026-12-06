/*
 * LD_PRELOAD shim for the proot guest. Android refuses link(2) for apps (EPERM/EACCES), but apk and
 * friends need hard links. When the real call is refused, copy the file instead.
 * Freestanding: raw aarch64 syscalls, only __errno_location comes from the guest's musl.
 */
typedef long L;
extern int *__errno_location(void);

static L sc(L n, L a, L b, L c, L d, L e) {
    register L x8 __asm__("x8") = n;
    register L x0 __asm__("x0") = a;
    register L x1 __asm__("x1") = b;
    register L x2 __asm__("x2") = c;
    register L x3 __asm__("x3") = d;
    register L x4 __asm__("x4") = e;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4) : "memory", "cc");
    return x0;
}

enum { S_FCHMOD = 52, S_OPENAT = 56, S_CLOSE = 57, S_READ = 63, S_WRITE = 64, S_FSTAT = 80, S_LINKAT = 37, S_UNLINKAT = 35 };
enum { EPERM_ = 1, EACCES_ = 13, EMLINK_ = 31 };

static int fail(L r) {
    *__errno_location() = (int)-r;
    return -1;
}

static L copy_instead(int od, const char *op, int nd, const char *np) {
    L in = sc(S_OPENAT, od, (L)op, 0 /* O_RDONLY */, 0, 0);
    if (in < 0) return in;
    unsigned char st[128];
    L r = sc(S_FSTAT, in, (L)st, 0, 0, 0);
    if (r < 0) {
        sc(S_CLOSE, in, 0, 0, 0, 0);
        return r;
    }
    unsigned mode = *(unsigned *)(st + 16) & 07777;
    L out = sc(S_OPENAT, nd, (L)np, 0x1 | 0x40 | 0x80 /* O_WRONLY|O_CREAT|O_EXCL */, 0600, 0);
    if (out < 0) {
        sc(S_CLOSE, in, 0, 0, 0, 0);
        return out;
    }
    unsigned char buf[16384];
    for (;;) {
        L n = sc(S_READ, in, (L)buf, sizeof buf, 0, 0);
        if (n < 0) { r = n; break; }
        if (n == 0) { r = 0; break; }
        L off = 0;
        while (off < n) {
            L w = sc(S_WRITE, out, (L)(buf + off), n - off, 0, 0);
            if (w <= 0) { r = w < 0 ? w : -5; goto done; }
            off += w;
        }
    }
done:
    if (r == 0) sc(S_FCHMOD, out, mode, 0, 0, 0);
    sc(S_CLOSE, out, 0, 0, 0, 0);
    sc(S_CLOSE, in, 0, 0, 0, 0);
    if (r < 0) sc(S_UNLINKAT, nd, (L)np, 0, 0, 0);
    return r;
}

/* Failures are appended to /tmp/ned-sys.log so they can be read back (apk hides the errno). */
static void logfail(const char *what, L err, const char *a, const char *b) {
    L fd = sc(56, -100, (L)"/tmp/ned-sys.log", 0x1 | 0x40 | 0x400 /* O_WRONLY|O_CREAT|O_APPEND */, 0644, 0);
    if (fd < 0) return;
    char buf[1100];
    int n = 0;
    const char *parts[4] = {what, 0, a, b};
    char num[12];
    int k = 0;
    L e = err < 0 ? -err : err;
    do { num[k++] = (char)('0' + e % 10); e /= 10; } while (e && k < 11);
    for (int i = 0; i < 4; i++) {
        if (i == 1) {
            buf[n++] = ' ';
            while (k) buf[n++] = num[--k];
            buf[n++] = ' ';
            continue;
        }
        const char *p = parts[i];
        if (i == 3) { buf[n++] = ' '; buf[n++] = '>'; buf[n++] = ' '; }
        if (!p) p = "?";
        for (int j = 0; p[j] && n < 1080; j++) buf[n++] = p[j];
    }
    buf[n++] = '\n';
    sc(S_WRITE, fd, (L)buf, n, 0, 0);
    sc(S_CLOSE, fd, 0, 0, 0, 0);
}

int renameat(int od, const char *op, int nd, const char *np) {
    L r = sc(38 /* renameat */, od, (L)op, nd, (L)np, 0);
    if (r < 0) logfail("renameat", r, op, np);
    return r == 0 ? 0 : fail(r);
}

int rename(const char *op, const char *np) {
    return renameat(-100, op, -100, np);
}

int linkat(int od, const char *op, int nd, const char *np, int flags) {
    L r = sc(S_LINKAT, od, (L)op, nd, (L)np, flags);
    if (r == 0) return 0;
    if (r == -EPERM_ || r == -EACCES_ || r == -EMLINK_) r = copy_instead(od, op, nd, np);
    if (r < 0) logfail("linkat", r, op, np);
    return r == 0 ? 0 : fail(r);
}

int link(const char *op, const char *np) {
    return linkat(-100 /* AT_FDCWD */, op, -100, np, 0);
}
