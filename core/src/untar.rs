//! Safe .tar.gz extraction for root filesystems (symlinks, hard links, modes; no device nodes,
//! no absolute paths, no `..`). Android has no usable `tar` for this, and no zlib in the NDK we link.

use flate2::read::GzDecoder;
use std::fs::{self, File, Permissions};
use std::io::{self, BufReader};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use tar::{Archive, EntryType};

#[derive(Debug, Default)]
pub struct Report {
    pub entries: usize,
    pub skipped: usize,
    pub errors: Vec<String>,
}

/// Relative, normalised path without `..` / root components.
fn safe_rel(p: &Path) -> Option<PathBuf> {
    let mut out = PathBuf::new();
    for c in p.components() {
        match c {
            Component::Normal(x) => out.push(x),
            Component::CurDir => {}
            _ => return None,
        }
    }
    if out.as_os_str().is_empty() {
        None
    } else {
        Some(out)
    }
}

/// True when no ancestor of `dest/rel` (below `dest`) is a symlink, so writes cannot escape `dest`.
fn ancestors_clean(dest: &Path, rel: &Path) -> bool {
    let mut cur = dest.to_path_buf();
    let comps: Vec<_> = rel.components().collect();
    for c in &comps[..comps.len().saturating_sub(1)] {
        cur.push(c);
        match fs::symlink_metadata(&cur) {
            Ok(m) if m.file_type().is_symlink() => return false,
            _ => {}
        }
    }
    true
}

fn remove_existing_non_dir(p: &Path) {
    if let Ok(m) = fs::symlink_metadata(p) {
        if !m.is_dir() {
            let _ = fs::remove_file(p);
        }
    }
}

pub fn untar_gz(archive: &Path, dest: &Path) -> io::Result<Report> {
    let mut ar = Archive::new(GzDecoder::new(BufReader::new(File::open(archive)?)));
    fs::create_dir_all(dest)?;
    let mut rep = Report::default();
    let mut hard: Vec<(PathBuf, PathBuf)> = Vec::new();
    let note = |rep: &mut Report, msg: String| {
        if rep.errors.len() < 20 {
            rep.errors.push(msg);
        }
    };

    for entry in ar.entries()? {
        let mut entry = entry?;
        let raw = entry.path()?.into_owned();
        let Some(rel) = safe_rel(&raw) else {
            rep.skipped += 1;
            continue;
        };
        if !ancestors_clean(dest, &rel) {
            rep.skipped += 1;
            note(&mut rep, format!("{}: path goes through a symlink", raw.display()));
            continue;
        }
        let target = dest.join(&rel);
        let mode = entry.header().mode().unwrap_or(0o644) & 0o777;
        let kind = entry.header().entry_type();
        let result: io::Result<()> = (|| {
            match kind {
                EntryType::Directory => {
                    fs::create_dir_all(&target)?;
                    fs::set_permissions(&target, Permissions::from_mode(mode | 0o700))?;
                }
                EntryType::Regular | EntryType::Continuous => {
                    if let Some(parent) = target.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    remove_existing_non_dir(&target);
                    let mut out = File::create(&target)?;
                    io::copy(&mut entry, &mut out)?;
                    drop(out);
                    fs::set_permissions(&target, Permissions::from_mode(mode | 0o600))?;
                }
                EntryType::Symlink => {
                    if let Some(parent) = target.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    let link = entry
                        .link_name()?
                        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "symlink without target"))?
                        .into_owned();
                    remove_existing_non_dir(&target);
                    symlink(link, &target)?;
                }
                EntryType::Link => {
                    let src = entry
                        .link_name()?
                        .and_then(|l| safe_rel(&l))
                        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "bad hard link"))?;
                    hard.push((dest.join(src), target.clone()));
                }
                _ => rep.skipped += 1, // devices, fifos, pax headers...
            }
            Ok(())
        })();
        match result {
            Ok(()) => rep.entries += 1,
            Err(e) => note(&mut rep, format!("{}: {}", rel.display(), e)),
        }
    }

    // Hard links last, so their targets exist. Some Android file systems refuse link(2): copy instead.
    for (src, link) in hard {
        if let Some(parent) = link.parent() {
            let _ = fs::create_dir_all(parent);
        }
        remove_existing_non_dir(&link);
        if fs::hard_link(&src, &link).is_err() {
            if let Err(e) = fs::copy(&src, &link) {
                note(&mut rep, format!("{}: {}", link.display(), e));
            }
        }
        rep.entries += 1;
    }
    Ok(rep)
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::GzEncoder;
    use flate2::Compression;
    use std::io::Write;
    use tar::{Builder, Header};

    fn tmp(name: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("ned-untar-{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&p);
        fs::create_dir_all(&p).unwrap();
        p
    }

    fn header(kind: EntryType, mode: u32, size: u64) -> Header {
        let mut h = Header::new_gnu();
        h.set_entry_type(kind);
        h.set_mode(mode);
        h.set_size(size);
        h
    }

    fn build() -> Vec<u8> {
        let mut b = Builder::new(GzEncoder::new(Vec::new(), Compression::fast()));
        let mut h = header(EntryType::Directory, 0o555, 0);
        b.append_data(&mut h, "d/", io::empty()).unwrap();
        let mut h = header(EntryType::Regular, 0o755, 5);
        b.append_data(&mut h, "d/run.sh", &b"hello"[..]).unwrap();
        let mut h = header(EntryType::Symlink, 0o777, 0);
        b.append_link(&mut h, "ln", "d/run.sh").unwrap();
        let mut h = header(EntryType::Link, 0o755, 0);
        b.append_link(&mut h, "hl", "d/run.sh").unwrap();
        let mut h = header(EntryType::Char, 0o666, 0);
        b.append_data(&mut h, "dev-null", io::empty()).unwrap();
        // hostile entry: ../evil (written as raw bytes; the builder API refuses `..`)
        let mut h = header(EntryType::Regular, 0o644, 3);
        h.as_old_mut().name[..8].copy_from_slice(b"../evil\0");
        h.set_cksum();
        b.append(&h, &b"bad"[..]).unwrap();
        let gz = b.into_inner().unwrap();
        gz.finish().unwrap()
    }

    #[test]
    fn extracts_safely() {
        let root = tmp("ok");
        let archive = root.join("a.tar.gz");
        fs::File::create(&archive).unwrap().write_all(&build()).unwrap();
        let dest = root.join("rootfs");
        let rep = untar_gz(&archive, &dest).unwrap();

        assert_eq!(fs::read_to_string(dest.join("d/run.sh")).unwrap(), "hello");
        assert!(fs::metadata(dest.join("d/run.sh")).unwrap().permissions().mode() & 0o111 != 0);
        assert_eq!(fs::read_link(dest.join("ln")).unwrap(), PathBuf::from("d/run.sh"));
        assert_eq!(fs::read_to_string(dest.join("hl")).unwrap(), "hello");
        assert!(!dest.join("dev-null").exists(), "device nodes are skipped");
        assert!(!root.join("evil").exists(), "path traversal must be refused");
        assert!(rep.skipped >= 2, "{:?}", rep);
        assert!(rep.errors.is_empty(), "{:?}", rep.errors);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn missing_archive_is_an_error() {
        assert!(untar_gz(Path::new("/nonexistent/x.tar.gz"), Path::new("/tmp/ned-x")).is_err());
    }
}
