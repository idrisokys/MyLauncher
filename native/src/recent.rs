//! "Geçmiş" taraması: depolamadaki gizli olmayan, en son değiştirilen [limit] dosyayı (her biçim) bulur.
//! Kurallar:
//!  - adı "." ile başlayan dosya ve klasörler atlanır (gizli klasörlerin içine girilmez),
//!  - kök altındaki "Android" klasörü tamamen atlanır,
//!  - sonuç yeniden eskiye sıralıdır; eşit tarihte yola göre.
//! Klasörler birkaç iş parçacığıyla paralel gezilir; her iş parçacığı yalnızca kendi en yeni [limit] öğesini tutar,
//! bellek tarama boyutundan bağımsız sabit kalır.

use crate::scan::{mtime_ms, Found};
use crate::util::cpu_threads;
use std::cmp::Reverse;
use std::collections::{BinaryHeap, HashSet};
use std::fs;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;

/// En yeni [limit] öğeyi tutan sınırlı yığın (en eski öğe tepede durur).
struct Top {
    limit: usize,
    heap: BinaryHeap<Reverse<(i64, String)>>,
}

impl Top {
    fn new(limit: usize) -> Self {
        Top { limit, heap: BinaryHeap::new() }
    }

    /// Bu tarihli öğe listeye girecek mi? (Girmeyecekse yol metni hiç üretilmez.)
    fn wants(&self, mt: i64) -> bool {
        if self.limit == 0 {
            return false;
        }
        self.heap.len() < self.limit || self.heap.peek().map_or(true, |Reverse((m, _))| mt > *m)
    }

    fn push(&mut self, mt: i64, path: String) {
        if self.limit == 0 {
            return;
        }
        self.heap.push(Reverse((mt, path)));
        if self.heap.len() > self.limit {
            self.heap.pop();
        }
    }
}

/// [exts]: Some ise yalnızca bu uzantılar (küçük harf) alınır, uzantısız dosyalar dışarıda kalır; None ise her dosya.
pub fn scan_recent(root: &str, limit: usize, exts: Option<&HashSet<String>>) -> Vec<Found> {
    let root_p = PathBuf::from(root);
    let skip = root_p.join("Android");
    let queue: Mutex<Vec<PathBuf>> = Mutex::new(vec![root_p]);
    let pending = AtomicUsize::new(1);
    let out: Mutex<Vec<(i64, String)>> = Mutex::new(Vec::new());
    let threads = cpu_threads(2, 6);

    std::thread::scope(|s| {
        for _ in 0..threads {
            s.spawn(|| {
                let mut top = Top::new(limit);
                loop {
                    let next = queue.lock().unwrap_or_else(|e| e.into_inner()).pop();
                    match next {
                        Some(dir) => {
                            // Panik olsa bile `pending` azalmalı; yoksa diğer iş parçacıkları sonsuza dek bekler.
                            let _ = catch_unwind(AssertUnwindSafe(|| {
                                visit(&dir, &skip, exts, &queue, &pending, &mut top)
                            }));
                            pending.fetch_sub(1, Ordering::AcqRel);
                        }
                        None => {
                            if pending.load(Ordering::Acquire) == 0 {
                                break;
                            }
                            std::thread::sleep(std::time::Duration::from_micros(300));
                        }
                    }
                }
                let mut o = out.lock().unwrap_or_else(|e| e.into_inner());
                o.extend(top.heap.into_iter().map(|Reverse(x)| x));
            });
        }
    });

    let mut v = out.into_inner().unwrap_or_else(|e| e.into_inner());
    v.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    v.truncate(limit);
    v.into_iter().map(|(mtime, path)| Found { path, mtime }).collect()
}

fn visit(
    dir: &Path,
    skip: &Path,
    exts: Option<&HashSet<String>>,
    queue: &Mutex<Vec<PathBuf>>,
    pending: &AtomicUsize,
    top: &mut Top,
) {
    let rd = match fs::read_dir(dir) {
        Ok(r) => r,
        Err(_) => return,
    };
    for ent in rd.flatten() {
        let name_os = ent.file_name();
        let name = match name_os.to_str() {
            Some(n) => n,
            None => continue,
        };
        if name.starts_with('.') {
            continue;
        }
        let ft = match ent.file_type() {
            Ok(t) => t,
            Err(_) => continue,
        };
        let path = ent.path();

        // Sembolik bağ: hedefi dosyaysa dosya say, klasörse (döngü riski) atla.
        let (is_dir, is_file, symlink) = if ft.is_symlink() {
            match fs::metadata(&path) {
                Ok(m) => (false, m.is_file(), true),
                Err(_) => continue,
            }
        } else {
            (ft.is_dir(), ft.is_file(), false)
        };

        if is_dir {
            if path == skip {
                continue;
            }
            pending.fetch_add(1, Ordering::AcqRel);
            queue.lock().unwrap_or_else(|e| e.into_inner()).push(path);
        } else if is_file {
            if let Some(set) = exts {
                match name.rsplit_once('.') {
                    Some((_, e)) if set.contains(&e.to_ascii_lowercase()) => {}
                    _ => continue,
                }
            }
            let md = if symlink { fs::metadata(&path) } else { ent.metadata() };
            let mt = md.map(|m| mtime_ms(&m)).unwrap_or(0);
            if !top.wants(mt) {
                continue;
            }
            if let Some(p) = path.to_str() {
                top.push(mt, p.to_string());
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, SystemTime};

    fn tmp(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("myl_recent_{}_{}", tag, std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    fn put(d: &Path, rel: &str, age_secs: u64) {
        let p = d.join(rel);
        fs::create_dir_all(p.parent().unwrap()).unwrap();
        let f = fs::File::create(&p).unwrap();
        f.set_modified(SystemTime::now() - Duration::from_secs(age_secs)).unwrap();
    }

    fn rel(d: &Path, r: &[Found]) -> Vec<String> {
        r.iter().map(|f| f.path.trim_start_matches(d.to_str().unwrap()).to_string()).collect()
    }

    #[test]
    fn newest_first_every_format_skips_hidden_and_android_dir() {
        let d = tmp("all");
        put(&d, "a.jpg", 300);
        put(&d, "alt/b.mp3", 100);
        put(&d, "alt/derin/c.apk", 200);
        put(&d, "uzantisiz", 50);
        put(&d, ".gizli/d.jpg", 10);
        put(&d, ".f.jpg", 10);
        put(&d, "Android/data/e.jpg", 10);
        put(&d, "Android/obb/f.jpg", 10);
        put(&d, "Android/media/g.jpg", 10);
        let r = scan_recent(d.to_str().unwrap(), 100, None);
        assert_eq!(rel(&d, &r), vec!["/uzantisiz", "/alt/b.mp3", "/alt/derin/c.apk", "/a.jpg"]);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn keeps_only_newest_limit() {
        let d = tmp("limit");
        for i in 0..20u64 {
            put(&d, &format!("k{}/f{}.txt", i % 3, i), 1000 - i * 10);
        }
        let r = scan_recent(d.to_str().unwrap(), 5, None);
        assert_eq!(r.len(), 5);
        // En yeni 5: i = 19, 18, 17, 16, 15
        assert_eq!(rel(&d, &r), vec!["/k1/f19.txt", "/k0/f18.txt", "/k2/f17.txt", "/k1/f16.txt", "/k0/f15.txt"]);
        assert!(scan_recent(d.to_str().unwrap(), 0, None).is_empty());
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn extension_filter() {
        let d = tmp("ext");
        put(&d, "a.JPG", 30);
        put(&d, "b.mp4", 20);
        put(&d, "c.txt", 10);
        put(&d, "noext", 5);
        let set: HashSet<String> = ["jpg", "mp4"].iter().map(|s| s.to_string()).collect();
        let r = scan_recent(d.to_str().unwrap(), 100, Some(&set));
        assert_eq!(rel(&d, &r), vec!["/b.mp4", "/a.JPG"]);
        let empty: HashSet<String> = HashSet::new();
        assert!(scan_recent(d.to_str().unwrap(), 100, Some(&empty)).is_empty());
        let _ = fs::remove_dir_all(&d);
    }
}
