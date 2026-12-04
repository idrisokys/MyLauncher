//! Dosya meta verisi: klasör listesi (boyut/tarih/alt öğe sayısı).

use crate::scan::mtime_ms;
use crate::util::par_map;
use std::fs;
use std::path::Path;

pub struct Meta {
    pub name: String,
    pub is_dir: bool,
    pub size: u64,
    pub mtime: i64,
    pub children: u32,
}

/// Klasör içeriği; her öğe için boyut, tarih ve (klasörse) alt öğe sayısı. Okunamazsa None.
pub fn list_dir_meta(dir: &str) -> Option<Vec<Meta>> {
    let rd = fs::read_dir(dir).ok()?;
    // M1: UTF-8 olmayan ad BİLİNÇLİ atlanır: ad JNI üzerinden String olarak gidip gelir, bozulmuş (lossy) bir adla dosya
    // sonradan açılamaz/yeniden adlandırılamaz; Android'de (Java/ART dosya API'si UTF-8 varsayar) pratikte hiç görülmez.
    let names: Vec<String> = rd
        .flatten()
        .filter_map(|e| e.file_name().to_str().map(|s| s.to_string()))
        .collect();
    let base = Path::new(dir);
    let threads = if names.len() > 256 { 4 } else { 1 };
    Some(par_map(&names, threads, |name| {
        let p = base.join(name);
        match fs::metadata(&p) {
            Ok(md) => {
                let is_dir = md.is_dir();
                let children = if is_dir {
                    fs::read_dir(&p)
                        .map(|r| r.filter(|e| e.is_ok()).count() as u32)
                        .unwrap_or(0)
                } else {
                    0
                };
                Meta {
                    name: name.clone(),
                    is_dir,
                    size: if is_dir { 0 } else { md.len() },
                    mtime: mtime_ms(&md),
                    children,
                }
            }
            Err(_) => Meta { name: name.clone(), is_dir: false, size: 0, mtime: 0, children: 0 },
        }
    }))
}
