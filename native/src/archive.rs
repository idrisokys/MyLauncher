//! ZIP açma (paralel, zip-slip korumalı) ve ZIP oluşturma.

use crate::util::cpu_threads;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

fn es<E: ToString>(e: E) -> String {
    e.to_string()
}

/// A1: bir arşivden açılabilecek en çok toplam (beyan edilen açılmış) bayt ve giriş sayısı. Zip bombası depolamayı doldurmasın.
/// Gerçek boş alan denetimi Kotlin'de (FilesActivity.unzip); burası mutlak üst sınırdır.
const MAX_UNZIP_BYTES: u64 = 16 << 30;
const MAX_UNZIP_ENTRIES: usize = 100_000;

/// Arşivi `dest` içine açar; açılan giriş sayısını döndürür. Güvensiz yol (zip-slip) ve aşırı büyük arşiv (zip bombası) hata sayılır.
pub fn unzip(zip_path: &str, dest: &str) -> Result<usize, String> {
    unzip_limited(zip_path, dest, MAX_UNZIP_BYTES)
}

fn unzip_limited(zip_path: &str, dest: &str, max_total: u64) -> Result<usize, String> {
    let dest = PathBuf::from(dest);
    // A1: hiçbir şey yazmadan ÖNCE giriş sayısı ve beyan edilen toplam boyut denetlenir (merkezi dizinden; açma yok)
    let count = {
        let f = File::open(zip_path).map_err(es)?;
        let mut a = zip::ZipArchive::new(BufReader::new(f)).map_err(es)?;
        if a.len() > MAX_UNZIP_ENTRIES {
            return Err("zip çok fazla giriş içeriyor".to_string());
        }
        let mut total = 0u64;
        for i in 0..a.len() {
            let e = a.by_index_raw(i).map_err(es)?;
            total = total.saturating_add(e.size());
            if total > max_total {
                return Err("zip açıldığında çok büyük".to_string());
            }
        }
        a.len()
    };
    fs::create_dir_all(&dest).map_err(es)?;
    let threads = if count < 16 { 1 } else { cpu_threads(1, 4) };
    let err: Mutex<Option<String>> = Mutex::new(None);
    std::thread::scope(|s| {
        for part in 0..threads {
            let dest = &dest;
            let err = &err;
            s.spawn(move || {
                if let Err(e) = extract_part(zip_path, dest, part, threads) {
                    let mut g = err.lock().unwrap();
                    if g.is_none() {
                        *g = Some(e);
                    }
                }
            });
        }
    });
    match err.into_inner().unwrap() {
        Some(e) => Err(e),
        None => Ok(count),
    }
}

fn extract_part(zip_path: &str, dest: &Path, part: usize, parts: usize) -> Result<(), String> {
    let f = File::open(zip_path).map_err(es)?;
    let mut ar = zip::ZipArchive::new(BufReader::with_capacity(256 * 1024, f)).map_err(es)?;
    let mut i = part;
    while i < ar.len() {
        let mut e = ar.by_index(i).map_err(es)?;
        let rel = match e.enclosed_name() {
            Some(p) => p,
            None => return Err("zip-slip".to_string()),
        };
        let out = dest.join(rel);
        let declared = e.size();
        if e.is_dir() {
            fs::create_dir_all(&out).map_err(es)?;
        } else {
            if let Some(p) = out.parent() {
                fs::create_dir_all(p).map_err(es)?;
            }
            let mut w = BufWriter::with_capacity(256 * 1024, File::create(&out).map_err(es)?);
            // A1: başlıkta yalan söyleyen girişe karşı: beyan edilen boyuttan 1 bayt fazlası okunursa hata (toplam <= beyan toplamı <= sınır)
            let n = io::copy(&mut (&mut e).take(declared.saturating_add(1)), &mut w).map_err(es)?;
            if n > declared {
                return Err("zip girişi beyan ettiği boyutu aşıyor".to_string());
            }
            w.flush().map_err(es)?;
        }
        i += parts;
    }
    Ok(())
}

/// `sources` (dosya/klasör) öğelerini ZIP'e yazar; her öğe kendi adıyla kökte yer alır. Dosya sayısını döndürür.
pub fn zip_paths(sources: &[String], dest_zip: &str) -> Result<usize, String> {
    let file = File::create(dest_zip).map_err(es)?;
    // Hedef ZIP kaynakların içindeyse kendi kendini paketlemesin.
    let dest_canon = Path::new(dest_zip).canonicalize().ok();
    let mut zw = zip::ZipWriter::new(BufWriter::with_capacity(256 * 1024, file));
    let opts = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    let mut n = 0usize;
    for s in sources {
        let p = Path::new(s);
        let name = p.file_name().and_then(|x| x.to_str()).ok_or_else(|| "bad name".to_string())?;
        add_path(&mut zw, p, name, &opts, dest_canon.as_deref(), &mut n)?;
    }
    zw.finish().map_err(es)?.flush().map_err(es)?;
    Ok(n)
}

fn add_path<W: Write + io::Seek>(
    zw: &mut zip::ZipWriter<W>,
    p: &Path,
    name: &str,
    opts: &zip::write::SimpleFileOptions,
    skip: Option<&Path>,
    n: &mut usize,
) -> Result<(), String> {
    if let (Some(sk), Ok(c)) = (skip, p.canonicalize()) {
        if c == sk {
            return Ok(());
        }
    }
    let md = fs::metadata(p).map_err(es)?;
    if md.is_dir() {
        zw.add_directory(format!("{}/", name), opts.clone()).map_err(es)?;
        let mut kids: Vec<_> = fs::read_dir(p).map_err(es)?.flatten().collect();
        kids.sort_by_key(|e| e.file_name());
        for k in kids {
            let kn = match k.file_name().to_str() {
                Some(x) => x.to_string(),
                None => continue,
            };
            add_path(zw, &k.path(), &format!("{}/{}", name, kn), opts, skip, n)?;
        }
    } else if md.is_file() {
        // A4: 4 GiB ve üzeri tek dosya için ZIP64 başlığı şart (`large_file(true)` olmadan yazma hata verirdi). Yalnızca gerekirse
        // açılır: küçük dosyalarda ek ZIP64 alanı eski arşiv araçlarıyla uyumu bozmasın diye eklenmez.
        let fo = opts.clone().large_file(md.len() >= u32::MAX as u64);
        zw.start_file(name, fo).map_err(es)?;
        let mut r = BufReader::with_capacity(256 * 1024, File::open(p).map_err(es)?);
        io::copy(&mut r, zw).map_err(es)?;
        *n += 1;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("myl_arch_{}_{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    fn make_zip(base: &Path) -> String {
        let src = base.join("kaynak");
        fs::create_dir_all(src.join("alt")).unwrap();
        fs::write(src.join("a.txt"), "merhaba dünya").unwrap();
        fs::write(src.join("alt/b.txt"), vec![b'x'; 5000]).unwrap();
        let z = base.join("t.zip").to_str().unwrap().to_string();
        zip_paths(&[src.to_str().unwrap().to_string()], &z).unwrap();
        z
    }

    #[test]
    fn roundtrip_still_works_under_limits() {
        let b = tmp("rt");
        let z = make_zip(&b);
        let out = b.join("cikti");
        let n = unzip(&z, out.to_str().unwrap()).unwrap();
        assert!(n >= 2);
        assert_eq!(fs::read_to_string(out.join("kaynak/a.txt")).unwrap(), "merhaba dünya");
        assert_eq!(fs::read(out.join("kaynak/alt/b.txt")).unwrap().len(), 5000);
        let _ = fs::remove_dir_all(b);
    }

    #[test]
    fn declared_total_over_limit_is_rejected_before_writing_anything() {
        let b = tmp("lim");
        let z = make_zip(&b);
        let out = b.join("cikti");
        // toplam 5014 bayt (14 + 5000); sınır 1000 -> hata ve hedef klasör HİÇ oluşmaz
        assert!(unzip_limited(&z, out.to_str().unwrap(), 1000).is_err());
        assert!(!out.exists());
        // sınırın tam altında hata, tam sınırda başarı
        assert!(unzip_limited(&z, out.to_str().unwrap(), 5013).is_err());
        assert!(!out.exists());
        assert!(unzip_limited(&z, out.to_str().unwrap(), 5014).is_ok());
        let _ = fs::remove_dir_all(b);
    }
}

