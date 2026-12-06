//! Pseudo-terminal: run a command attached to a PTY and talk to it through the master side.

use std::fs::File;
use std::io;
use std::os::unix::io::{FromRawFd, RawFd};
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;

pub struct Pty {
    master: RawFd,
    pid: i32,
    child: Mutex<Child>,
}

fn cvt(r: i32) -> io::Result<i32> {
    if r < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(r)
    }
}

fn set_winsize(fd: RawFd, rows: u16, cols: u16) {
    let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
    unsafe {
        libc::ioctl(fd, libc::TIOCSWINSZ as _, &ws);
    }
}

/// Start `argv` with exactly `env` as its environment, on a fresh PTY of the given size.
pub fn spawn(argv: &[String], env: &[(String, String)], cwd: Option<&str>, rows: u16, cols: u16) -> io::Result<Pty> {
    if argv.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "empty command"));
    }
    unsafe {
        let master = cvt(libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC))?;
        let started = (|| -> io::Result<Child> {
            cvt(libc::grantpt(master))?;
            cvt(libc::unlockpt(master))?;
            let mut name = [0 as libc::c_char; 128];
            let r = libc::ptsname_r(master, name.as_mut_ptr(), name.len());
            if r != 0 {
                return Err(io::Error::from_raw_os_error(r));
            }
            let slave = cvt(libc::open(name.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC))?;
            set_winsize(master, rows, cols);
            let mut t: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(slave, &mut t) == 0 {
                t.c_iflag |= libc::IUTF8;
                libc::tcsetattr(slave, libc::TCSANOW, &t);
            }
            let dup_stdio = |fd: RawFd| -> io::Result<Stdio> {
                let d = cvt(libc::dup(fd))?;
                Ok(Stdio::from(File::from_raw_fd(d)))
            };
            let mut cmd = Command::new(&argv[0]);
            cmd.args(&argv[1..]).env_clear();
            for (k, v) in env {
                cmd.env(k, v);
            }
            if let Some(c) = cwd {
                cmd.current_dir(c);
            }
            let stdio = (dup_stdio(slave), dup_stdio(slave), dup_stdio(slave));
            let (Ok(i), Ok(o), Ok(e)) = stdio else {
                libc::close(slave);
                return Err(io::Error::last_os_error());
            };
            cmd.stdin(i).stdout(o).stderr(e);
            cmd.pre_exec(|| {
                libc::setsid();
                libc::ioctl(0, libc::TIOCSCTTY as _, 0);
                Ok(())
            });
            let child = cmd.spawn();
            libc::close(slave);
            child
        })();
        match started {
            Ok(child) => Ok(Pty { master, pid: child.id() as i32, child: Mutex::new(child) }),
            Err(e) => {
                libc::close(master);
                Err(e)
            }
        }
    }
}

impl Pty {
    /// Blocking read from the terminal output. `Ok(0)` / `Err(EIO)` mean the child side is gone.
    pub fn read(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let n = unsafe { libc::read(self.master, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n >= 0 {
                return Ok(n as usize);
            }
            let e = io::Error::last_os_error();
            if e.kind() != io::ErrorKind::Interrupted {
                return Err(e);
            }
        }
    }

    pub fn write_all(&self, mut data: &[u8]) -> io::Result<()> {
        while !data.is_empty() {
            let n = unsafe { libc::write(self.master, data.as_ptr() as *const libc::c_void, data.len()) };
            if n < 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(e);
            }
            data = &data[n as usize..];
        }
        Ok(())
    }

    pub fn resize(&self, rows: u16, cols: u16) {
        set_winsize(self.master, rows, cols);
    }

    /// Hang up the session's process group (the shell and everything it started).
    pub fn kill(&self) {
        unsafe {
            libc::kill(-self.pid, libc::SIGHUP);
            libc::kill(-self.pid, libc::SIGKILL);
            libc::kill(self.pid, libc::SIGKILL);
        }
    }

    /// Wait for the child; returns its exit code, or 128+signal.
    pub fn wait(&self) -> i32 {
        match self.child.lock() {
            Ok(mut c) => match c.wait() {
                Ok(s) => s.code().unwrap_or_else(|| 128 + s.signal().unwrap_or(0)),
                Err(_) => -1,
            },
            Err(_) => -1,
        }
    }
}

impl Drop for Pty {
    fn drop(&mut self) {
        unsafe {
            libc::close(self.master);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(script: &str, rows: u16, cols: u16) -> (String, i32) {
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), script.to_string()];
        let env = vec![("PATH".to_string(), "/usr/bin:/bin".to_string())];
        let p = spawn(&argv, &env, None, rows, cols).expect("spawn");
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        loop {
            match p.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => out.extend_from_slice(&buf[..n]),
            }
        }
        let code = p.wait();
        (String::from_utf8_lossy(&out).into_owned(), code)
    }

    #[test]
    fn output_and_exit_code() {
        let (out, code) = run("printf hello; exit 3", 24, 80);
        assert!(out.contains("hello"), "{out:?}");
        assert_eq!(code, 3);
    }

    #[test]
    fn window_size_is_applied() {
        let (out, code) = run("stty size", 30, 100);
        assert_eq!(code, 0);
        assert!(out.contains("30 100"), "{out:?}");
    }

    #[test]
    fn has_a_controlling_tty_and_echoes_input() {
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "read x; echo got:$x; test -t 0 && echo tty".to_string()];
        let env = vec![("PATH".to_string(), "/usr/bin:/bin".to_string())];
        let p = spawn(&argv, &env, None, 24, 80).unwrap();
        p.write_all(b"abc\n").unwrap();
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        while let Ok(n) = p.read(&mut buf) {
            if n == 0 {
                break;
            }
            out.extend_from_slice(&buf[..n]);
        }
        let s = String::from_utf8_lossy(&out);
        assert!(s.contains("got:abc") && s.contains("tty"), "{s:?}");
        assert_eq!(p.wait(), 0);
    }

    #[test]
    fn kill_stops_a_sleeping_child() {
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 30".to_string()];
        let p = spawn(&argv, &[("PATH".to_string(), "/usr/bin:/bin".to_string())], None, 24, 80).unwrap();
        p.kill();
        assert!(p.wait() >= 128);
    }

    #[test]
    fn bad_command_is_an_error() {
        assert!(spawn(&["/definitely/not/here".to_string()], &[], None, 24, 80).is_err());
    }
}
