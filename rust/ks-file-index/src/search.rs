//! Parallel, cancellable search across all drive [`Store`]s with deterministic ranking.

use std::cmp::Ordering;
use std::collections::BinaryHeap;
use std::ffi::OsStr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering as AtomicOrd};
use std::time::Instant;

use crate::name;
use crate::query::{Query, Term};
use crate::store::{DIR, FREE, LOW_AREA, NONE, SYSTEM_AREA, Store};
use crate::types::{Attributes, DriveId, Error, Filter, FolderId, Hit, Kind, MatchClass, Result, SearchResult, Sort};

pub(crate) struct SearchDrive<'a> {
    pub id: DriveId,
    pub connected: bool,
    pub store: &'a Store,
    /// Precomputed area rank per directory slot: 0=own, 1=low, 2=system.
    pub dir_area: &'a [u8],
}

/// Computes `dir_area` (0 = user's own, 1 = low/program/hidden, 2 = system) for every directory slot.
pub(crate) fn compute_dir_area(store: &Store) -> Vec<u8> {
    let mut out = vec![0u8; store.dirs.len()];
    let mut stack = Vec::with_capacity(64);
    for &root in &store.roots {
        stack.push((root, 0u8));
    }
    while let Some((slot, parent_rank)) = stack.pop() {
        let entry = store.dirs[slot as usize].entry;
        let f = store.flags[entry as usize];
        let own = if f & SYSTEM_AREA != 0 {
            2
        } else if f & LOW_AREA != 0 {
            parent_rank.max(1)
        } else {
            parent_rank
        };
        out[slot as usize] = own;
        let mut child = store.dirs[slot as usize].first;
        while child != NONE {
            if store.flags[child as usize] & DIR != 0 {
                stack.push((store.size[child as usize], own));
            }
            child = store.next[child as usize];
        }
    }
    out
}

/// The kind of a file by its real ending. `None`: none of the buttons.
pub fn kind_of(name: &OsStr) -> Option<Kind> {
    let raw = name::to_bytes(name);
    let ext = name::ending(&raw)?;
    kind_of_ext(ext)
}

fn kind_of_ext(ext: &[u8]) -> Option<Kind> {
    if !ext.is_ascii() {
        return None;
    }
    let mut buf = [0u8; 16];
    if ext.len() > buf.len() {
        return None;
    }
    for (dst, &b) in buf.iter_mut().zip(ext) {
        *dst = b.to_ascii_lowercase();
    }
    match &buf[..ext.len()] {
        b"jpg" | b"jpeg" | b"png" | b"gif" | b"webp" | b"bmp" | b"heic" | b"heif" | b"avif"
        | b"tiff" | b"tif" | b"raw" | b"cr2" | b"nef" | b"arw" | b"dng" | b"svg" | b"ico" | b"jxl" => Some(Kind::Photos),
        b"mp4" | b"mkv" | b"mov" | b"avi" | b"webm" | b"m4v" | b"wmv" | b"flv" | b"ts" | b"m2ts"
        | b"mpg" | b"mpeg" | b"3gp" => Some(Kind::Films),
        b"mp3" | b"flac" | b"wav" | b"m4a" | b"aac" | b"ogg" | b"opus" | b"wma" | b"alac" | b"aiff"
        | b"mid" | b"midi" => Some(Kind::Music),
        b"pdf" | b"doc" | b"docx" | b"xls" | b"xlsx" | b"ppt" | b"pptx" | b"odt" | b"ods" | b"odp"
        | b"txt" | b"md" | b"rtf" | b"csv" | b"epub" | b"json" | b"xml" | b"html" | b"htm" => Some(Kind::Documents),
        b"apk" | b"apks" | b"xapk" | b"aab" => Some(Kind::Apks),
        b"zip" | b"rar" | b"7z" | b"tar" | b"gz" | b"bz2" | b"xz" | b"zst" | b"tgz" | b"tbz2"
        | b"txz" | b"iso" | b"dmg" => Some(Kind::Archives),
        _ => None,
    }
}

#[derive(Clone, Copy)]
struct Candidate {
    drive_idx: u16,
    entry: u32,
    class: MatchClass,
    area: u8,
    size: u64,
    modified: i64,
    name_len: u32,
    sort: Sort,
    descending: bool,
}

impl Candidate {
    /// Returns ordering where `Greater` means "worse" (so a max-heap pops the worst item).
    fn cmp_key(&self, other: &Self, drives: &[SearchDrive<'_>]) -> Ordering {
        let primary = match self.sort {
            Sort::Best => (self.class as u8, self.area, self.name_len)
                .cmp(&(other.class as u8, other.area, other.name_len)),
            Sort::Name => {
                let a = drives[self.drive_idx as usize].store.raw_name(self.entry);
                let b = drives[other.drive_idx as usize].store.raw_name(other.entry);
                let ord = cmp_ascii_ci(a, b);
                if self.descending { ord.reverse() } else { ord }
            }
            Sort::Size => {
                let ord = self.size.cmp(&other.size);
                if self.descending { ord.reverse() } else { ord }
            }
            Sort::Modified => {
                let ord = self.modified.cmp(&other.modified);
                if self.descending { ord.reverse() } else { ord }
            }
        };
        primary.then_with(|| {
            let a = drives[self.drive_idx as usize].store.raw_name(self.entry);
            let b = drives[other.drive_idx as usize].store.raw_name(other.entry);
            cmp_ascii_ci(a, b)
                .then_with(|| drives[self.drive_idx as usize].id.cmp(&drives[other.drive_idx as usize].id))
                .then_with(|| self.entry.cmp(&other.entry))
        })
    }
}

struct HeapItem<'a> {
    cand: Candidate,
    drives: &'a [SearchDrive<'a>],
}

impl PartialEq for HeapItem<'_> {
    fn eq(&self, other: &Self) -> bool {
        self.cand.drive_idx == other.cand.drive_idx && self.cand.entry == other.cand.entry
    }
}
impl Eq for HeapItem<'_> {}
impl PartialOrd for HeapItem<'_> {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}
impl Ord for HeapItem<'_> {
    fn cmp(&self, other: &Self) -> Ordering {
        self.cand.cmp_key(&other.cand, self.drives)
    }
}

fn cmp_ascii_ci(a: &[u8], b: &[u8]) -> Ordering {
    for (&x, &y) in a.iter().zip(b) {
        let ord = x.to_ascii_lowercase().cmp(&y.to_ascii_lowercase());
        if ord != Ordering::Equal {
            return ord;
        }
    }
    a.len().cmp(&b.len())
}

#[inline]
fn find_sub_ascii_ci(hay: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    if needle.len() > hay.len() {
        return None;
    }
    let first = needle[0];
    let first_up = first.to_ascii_uppercase();
    let end = hay.len() - needle.len() + 1;
    let mut i = 0;
    while i < end {
        let b = hay[i];
        if b == first || b == first_up {
            let mut ok = true;
            for j in 1..needle.len() {
                if hay[i + j].to_ascii_lowercase() != needle[j] {
                    ok = false;
                    break;
                }
            }
            if ok {
                return Some(i);
            }
        }
        i += 1;
    }
    None
}

#[inline]
fn find_sub(hay: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    if needle.len() > hay.len() {
        return None;
    }
    let first = needle[0];
    let end = hay.len() - needle.len() + 1;
    let mut i = 0;
    while i < end {
        if hay[i] == first && &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

#[inline]
fn is_word_sep(b: u8) -> bool {
    matches!(b, b' ' | b'-' | b'_' | b'.' | b'(' | b')' | b'[' | b']' | b'{' | b'}' | b',' | b';' | b'/' | b'\\')
}

fn stem_end(bytes: &[u8]) -> usize {
    match bytes.iter().rposition(|&b| b == b'.') {
        Some(dot) if dot > 0 => dot,
        _ => bytes.len(),
    }
}

fn term_matches_bytes(term: &Term, bytes: &[u8], ascii_fold: bool) -> Option<(usize, bool)> {
    match term {
        Term::Literal(lit) => {
            let pos = if ascii_fold { find_sub_ascii_ci(bytes, lit) } else { find_sub(bytes, lit) }?;
            let whole = bytes.len() == lit.len() || stem_end(bytes) == lit.len() && pos == 0;
            Some((pos, whole))
        }
        Term::Wildcard(w) => {
            let ok = if ascii_fold && w.ascii {
                w.matches_ascii_fold(bytes)
            } else {
                w.matches_folded_bytes(bytes)
            };
            ok.then_some((0, true))
        }
    }
}

fn classify_match(name_bytes: &[u8], terms: &[Term], ascii_fold: bool) -> Option<MatchClass> {
    if terms.is_empty() {
        return Some(MatchClass::WholeName);
    }
    let mut any_start = false;
    let mut all_word_start = true;
    let mut all_whole = terms.len() == 1;
    for term in terms {
        let (pos, whole) = term_matches_bytes(term, name_bytes, ascii_fold)?;
        all_whole &= whole;
        if pos == 0 {
            any_start = true;
        } else {
            let ws = is_word_sep(name_bytes[pos - 1]);
            all_word_start &= ws;
        }
    }
    if all_whole {
        Some(MatchClass::WholeName)
    } else if any_start {
        Some(MatchClass::NameStart)
    } else if all_word_start {
        Some(MatchClass::WordStart)
    } else {
        Some(MatchClass::Anywhere)
    }
}

fn folder_matches_term(store: &Store, mut slot: u32, term: &Term, ascii_all: bool) -> bool {
    while slot != NONE {
        let entry = store.dirs[slot as usize].entry as usize;
        let (a, b, folded) = store.searched(entry);
        let bytes = &store.block[a..b];
        if !folded && ascii_all {
            if term_matches_bytes(term, bytes, true).is_some() {
                return true;
            }
        } else if folded {
            if term_matches_bytes(term, bytes, false).is_some() {
                return true;
            }
        } else {
            // Non-ASCII term against ASCII folder name cannot match.
        }
        slot = store.parent[entry];
    }
    false
}

fn compute_in_mask(store: &Store, in_paths: &[String]) -> Option<Vec<bool>> {
    if in_paths.is_empty() {
        return None;
    }
    let mut mask = vec![false; store.dirs.len()];
    let mut stack: Vec<(u32, String)> = Vec::with_capacity(64);
    for &root in &store.roots {
        let entry = store.dirs[root as usize].entry;
        let part = name::fold(&String::from_utf8_lossy(store.raw_name(entry))).replace('\\', "/");
        let norm = {
            let s = part.trim_end_matches('/');
            if s.is_empty() && part.starts_with('/') { "/".to_owned() } else { s.to_owned() }
        };
        stack.push((root, norm));
    }
    while let Some((slot, path)) = stack.pop() {
        mask[slot as usize] = in_paths.iter().all(|needle| {
            path.strip_prefix(needle.as_str())
                .is_some_and(|rest| rest.is_empty() || rest.starts_with('/') || needle.ends_with('/'))
        });
        let mut child = store.dirs[slot as usize].first;
        while child != NONE {
            if store.flags[child as usize] & DIR != 0 {
                let sub = store.size[child as usize];
                let part = name::fold(&String::from_utf8_lossy(store.raw_name(child))).replace('\\', "/");
                let mut next_path = String::with_capacity(path.len() + 1 + part.len());
                next_path.push_str(&path);
                if !next_path.ends_with('/') {
                    next_path.push('/');
                }
                next_path.push_str(&part);
                stack.push((sub, next_path));
            }
            child = store.next[child as usize];
        }
    }
    Some(mask)
}

pub(crate) fn folder_path(store: &Store, slot: u32) -> PathBuf {
    let chain = store.chain(slot);
    let mut path = PathBuf::new();
    for s in chain {
        let entry = store.dirs[s as usize].entry;
        let os = name::from_bytes(store.raw_name(entry));
        path.push(os);
    }
    path
}

fn ending_matches(raw: &[u8], allowed: &[Vec<u8>]) -> bool {
    let Some(ext) = name::ending(raw) else {
        return false;
    };
    let ext_low = if ext.is_ascii() {
        ext.iter().map(u8::to_ascii_lowercase).collect::<Vec<u8>>()
    } else {
        name::fold(&String::from_utf8_lossy(ext)).into_bytes()
    };
    allowed.iter().any(|want| {
        if want.contains(&b'.') {
            let name_low = raw.iter().map(u8::to_ascii_lowercase).collect::<Vec<u8>>();
            name_low.len() > want.len()
                && name_low.ends_with(want)
                && name_low[name_low.len() - want.len() - 1] == b'.'
        } else {
            &ext_low == want
        }
    })
}

pub(crate) fn run_search(
    drives: &[SearchDrive<'_>],
    text: &str,
    filter: &Filter,
    limit: usize,
    generation: &AtomicU64,
    my_gen: u64,
) -> Result<SearchResult> {
    let start = Instant::now();
    let query = Query::parse(text);
    let min_size = match (filter.min_size, query.min_size) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    let max_size = match (filter.max_size, query.max_size) {
        (Some(a), Some(b)) => Some(a.min(b)),
        (a, b) => a.or(b),
    };
    let has_size_limit = min_size.is_some() || max_size.is_some();
    let endings_low: Vec<Vec<u8>> = filter
        .endings
        .iter()
        .map(|e| name::fold(e.trim_start_matches('.')).into_bytes())
        .collect();
    let files_only = has_size_limit || !endings_low.is_empty() || matches!(filter.kind, Some(k) if k != Kind::Folders);
    let folders_only = matches!(filter.kind, Some(Kind::Folders));

    let total_entries: usize = drives
        .iter()
        .filter(|d| filter.drive.is_none_or(|id| id == d.id))
        .filter(|d| !filter.only_connected || d.connected)
        .map(|d| d.store.entries())
        .sum();
    let threads = if total_entries < 65_536 || filter.inside.is_some() {
        1
    } else {
        std::thread::available_parallelism().map_or(2, |n| n.get().clamp(2, 8))
    };

    let mut total_found = 0u64;
    let mut final_heap: BinaryHeap<HeapItem<'_>> = BinaryHeap::with_capacity(limit.min(1024) + 1);

    let in_masks: Vec<Option<Vec<bool>>> = drives
        .iter()
        .map(|d| compute_in_mask(d.store, &query.in_paths))
        .collect();

    let search_range = |d_idx: usize, range: std::ops::Range<usize>, cancelled: &AtomicU64| -> std::result::Result<(u64, BinaryHeap<HeapItem<'_>>), Error> {
        let drive = &drives[d_idx];
        let store = drive.store;
        let in_mask = in_masks[d_idx].as_deref();
        let mut heap: BinaryHeap<HeapItem<'_>> = BinaryHeap::with_capacity(limit.min(1024) + 1);
        let mut count = 0u64;
        let mut since_check = 0u32;

        for e in range {
            since_check += 1;
            if since_check == 8192 {
                since_check = 0;
                if cancelled.load(AtomicOrd::Relaxed) != my_gen {
                    return Err(Error::Cancelled);
                }
            }
            let f = store.flags[e];
            if f & FREE != 0 {
                continue;
            }
            let parent = store.parent[e];
            if parent == NONE {
                continue; // skip root marker entries themselves
            }
            let is_dir = f & DIR != 0;
            if files_only && is_dir {
                continue;
            }
            if folders_only && !is_dir {
                continue;
            }
            let area = if is_dir {
                drive.dir_area.get(store.size[e] as usize).copied().unwrap_or(0)
            } else {
                drive.dir_area.get(parent as usize).copied().unwrap_or(0)
            };
            if let Some(mask) = in_mask
                && !mask.get(parent as usize).copied().unwrap_or(false)
            {
                continue;
            }
            if !filter.show_system && area == 2 {
                continue;
            }

            // Size check (cheap, avoids name scan when filtered out).
            let size = if is_dir {
                store.dirs[store.size[e] as usize].sums.bytes
            } else {
                store.file_size(e as u32)
            };
            if let Some(min) = min_size && size < min {
                continue;
            }
            if let Some(max) = max_size && size > max {
                continue;
            }

            // Term matching on name first (zero alloc).
            let (a, b, folded) = store.searched(e);
            let sbytes = &store.block[a..b];
            let class = if query.terms.is_empty() {
                MatchClass::WholeName
            } else if !folded && query.all_ascii {
                match classify_match(sbytes, &query.terms, true) {
                    Some(c) => c,
                    None => {
                        let mut ok = true;
                        for term in &query.terms {
                            if term_matches_bytes(term, sbytes, true).is_none()
                                && !folder_matches_term(store, parent, term, true)
                            {
                                ok = false;
                                break;
                            }
                        }
                        if !ok {
                            continue;
                        }
                        MatchClass::InFolder
                    }
                }
            } else if folded {
                match classify_match(sbytes, &query.terms, false) {
                    Some(c) => c,
                    None => {
                        let mut ok = true;
                        for term in &query.terms {
                            if term_matches_bytes(term, sbytes, false).is_none()
                                && !folder_matches_term(store, parent, term, query.all_ascii)
                            {
                                ok = false;
                                break;
                            }
                        }
                        if !ok {
                            continue;
                        }
                        MatchClass::InFolder
                    }
                }
            } else {
                // Non-ASCII query term vs ASCII entry name: can only match via folder names.
                let mut ok = true;
                for term in &query.terms {
                    if !folder_matches_term(store, parent, term, false) {
                        ok = false;
                        break;
                    }
                }
                if !ok {
                    continue;
                }
                MatchClass::InFolder
            };

            if let Some(want_kind) = filter.kind
                && want_kind != Kind::Folders
                && kind_of_ext(name::ending(store.raw_name(e as u32)).unwrap_or(&[])) != Some(want_kind)
            {
                continue;
            }
            if !endings_low.is_empty() && !ending_matches(store.raw_name(e as u32), &endings_low) {
                continue;
            }

            count += 1;
            if limit == 0 {
                continue;
            }
            let cand = Candidate {
                drive_idx: d_idx as u16,
                entry: e as u32,
                class,
                area,
                size,
                modified: i64::from(store.modified[e]),
                name_len: (b - a) as u32,
                sort: filter.sort,
                descending: filter.descending,
            };
            if heap.len() < limit {
                heap.push(HeapItem { cand, drives });
            } else if let Some(top) = heap.peek()
                && cand.cmp_key(&top.cand, drives) == Ordering::Less
            {
                heap.pop();
                heap.push(HeapItem { cand, drives });
            }
        }
        Ok((count, heap))
    };

    for (d_idx, drive) in drives.iter().enumerate() {
        if let Some(want_drive) = filter.drive && want_drive != drive.id {
            continue;
        }
        if filter.only_connected && !drive.connected {
            continue;
        }
        if let Some(inside) = filter.inside {
            if inside.drive != drive.id || !drive.store.alive(inside.slot, inside.stamp) {
                continue;
            }
            let mut entries = Vec::new();
            let mut stack = vec![inside.slot];
            while let Some(slot) = stack.pop() {
                for e in drive.store.children(slot) {
                    entries.push(e as usize);
                    if drive.store.is_dir(e) {
                        stack.push(drive.store.size[e as usize]);
                    }
                }
            }
            for e in entries {
                if generation.load(AtomicOrd::Relaxed) != my_gen {
                    return Err(Error::Cancelled);
                }
                let (c, mut h) = search_range(d_idx, e..e + 1, generation)?;
                total_found += c;
                while let Some(item) = h.pop() {
                    if final_heap.len() < limit {
                        final_heap.push(item);
                    } else if let Some(top) = final_heap.peek()
                        && item.cand.cmp_key(&top.cand, drives) == Ordering::Less
                    {
                        final_heap.pop();
                        final_heap.push(item);
                    }
                }
            }
            continue;
        }

        let n = drive.store.entries();
        if n == 0 {
            continue;
        }
        if threads == 1 || n < 32_768 {
            let (c, mut h) = search_range(d_idx, 0..n, generation)?;
            total_found += c;
            while let Some(item) = h.pop() {
                if final_heap.len() < limit {
                    final_heap.push(item);
                } else if let Some(top) = final_heap.peek()
                    && item.cand.cmp_key(&top.cand, drives) == Ordering::Less
                {
                    final_heap.pop();
                    final_heap.push(item);
                }
            }
        } else {
            let chunk = n.div_ceil(threads);
            let results: Vec<Result<(u64, BinaryHeap<HeapItem<'_>>)>> = std::thread::scope(|s| {
                let mut handles = Vec::new();
                let mut lo = 0;
                while lo < n {
                    let hi = (lo + chunk).min(n);
                    handles.push(s.spawn(move || search_range(d_idx, lo..hi, generation)));
                    lo = hi;
                }
                handles.into_iter().map(|h| h.join().unwrap_or(Err(Error::Cancelled))).collect()
            });
            for res in results {
                let (c, mut h) = res?;
                total_found += c;
                while let Some(item) = h.pop() {
                    if final_heap.len() < limit {
                        final_heap.push(item);
                    } else if let Some(top) = final_heap.peek()
                        && item.cand.cmp_key(&top.cand, drives) == Ordering::Less
                    {
                        final_heap.pop();
                        final_heap.push(item);
                    }
                }
            }
        }
    }

    let mut winners = final_heap.into_sorted_vec();
    winners.truncate(limit);

    let hits = winners
        .into_iter()
        .map(|item| {
            let c = item.cand;
            let drive = &drives[c.drive_idx as usize];
            let store = drive.store;
            let e = c.entry as usize;
            let parent_slot = store.parent[e];
            let place = folder_path(store, parent_slot);
            let parent = Some(FolderId {
                drive: drive.id,
                slot: parent_slot,
                stamp: store.dirs[parent_slot as usize].stamp,
            });
            let folder = store.is_dir(c.entry).then(|| {
                let slot = store.size[e];
                FolderId { drive: drive.id, slot, stamp: store.dirs[slot as usize].stamp }
            });
            Hit {
                name: name::from_bytes(store.raw_name(c.entry)),
                place,
                parent,
                folder,
                drive: drive.id,
                connected: drive.connected,
                size: c.size,
                modified: c.modified,
                attributes: Attributes(store.flags[e]),
                class: c.class,
            }
        })
        .collect();

    Ok(SearchResult { hits, total: total_found, took: start.elapsed() })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::Batch;

    fn add_batch(store: &mut Store, slot: u32, items: &[(&[u8], u64, u32, u16)]) -> Vec<u32> {
        let mut b = Batch::default();
        for &(name, size, modified, flags) in items {
            let s = b.names.len();
            b.names.extend_from_slice(name);
            b.push(s, size, modified, modified, flags);
        }
        let mut subs = Vec::new();
        store.apply(slot, &b, 1, &mut subs);
        subs.into_iter().map(|s| s.slot).collect()
    }

    #[test]
    fn search_ranks_matches_filters_and_folds_unicode() {
        let mut store = Store::default();
        let root = store.add_root(b"/Users/dev");
        let subs = add_batch(&mut store, root, &[(b"Wedding", 0, 10, DIR), (b"Library", 0, 10, DIR), (b"notes.txt", 10, 10, 0)]);
        let wedding = subs[0];
        let lib = subs[1];
        add_batch(
            &mut store,
            wedding,
            &[
                (b"wedding.mp4", 2_000_000_000, 100, 0),
                (b"wedding 2019 part 1.mp4", 4_000_000_000, 101, 0),
                (b"my_wedding_2019.jpg", 500_000, 102, 0),
                (b"caf\xc3\xa9.apk", 50_000, 103, 0),
                (b"photo\xe2\x80\xaegpj.exe", 10_000, 104, 0),
                (b"party.mp4", 1_000, 105, 0),
            ],
        );
        add_batch(&mut store, lib, &[(b"wedding_cache.tmp", 999, 50, 0)]);

        let area = compute_dir_area(&store);
        let drives = [SearchDrive { id: DriveId(1), connected: true, store: &store, dir_area: &area }];
        let generation = AtomicU64::new(1);

        // Multi-word + system exclusion (Wedding dir + all 6 files inside it via InFolder; excludes Library)
        let res = run_search(&drives, "wedding", &Filter::default(), 50, &generation, 1).unwrap();
        assert_eq!(res.total, 7);
        assert_eq!(res.hits[0].class, MatchClass::WholeName);

        // Exact phrase + size filter
        let res = run_search(&drives, "\"wedding 2019\" >1GB", &Filter::default(), 50, &generation, 1).unwrap();
        assert_eq!(res.total, 1);
        assert_eq!(res.hits[0].name, "wedding 2019 part 1.mp4");

        // Wildcard + Unicode folding (cafe finds café.apk)
        let res = run_search(&drives, "cafe *.apk", &Filter::default(), 50, &generation, 1).unwrap();
        assert_eq!(res.total, 1);
        assert_eq!(res.hits[0].name, "caf\u{00E9}.apk");

        // in: filter + InFolder match
        let res = run_search(&drives, "party in:/users/dev/wedding", &Filter::default(), 50, &generation, 1).unwrap();
        assert_eq!(res.total, 1);

        // System switch shows Library entry
        let f_sys = Filter { show_system: true, ..Filter::default() };
        let res = run_search(&drives, "wedding", &f_sys, 50, &generation, 1).unwrap();
        assert_eq!(res.total, 8);

        // Kind from real ending despite bidi override
        assert_eq!(kind_of(OsStr::new("photo\u{202E}gpj.exe")), None);
        assert_eq!(kind_of(OsStr::new("app.APK")), Some(Kind::Apks));
    }

    #[test]
    #[ignore = "synthetic 1.1M search benchmark; run with --release -- --ignored --nocapture"]
    fn bench_search_1_1m_synthetic() {
        let mut store = Store::default();
        let root = store.add_root(b"C:\\");
        let top_dirs = 200u32;
        let files_per_dir = 5_500u32; // 1,100,000 synthetic files total
        let mut b = Batch::default();
        for d in 0..top_dirs {
            let s = b.names.len();
            b.names.extend_from_slice(format!("Project_{d:03}").as_bytes());
            b.push(s, 0, 1_700_000_000, 1_700_000_000, DIR);
        }
        let mut subs = Vec::new();
        store.apply(root, &b, 1, &mut subs);
        let dir_slots: Vec<u32> = subs.iter().map(|s| s.slot).collect();
        let exts = ["mp4", "jpg", "pdf", "apk", "zip", "rs", "txt", "mkv", "png", "docx"];
        for (di, slot) in dir_slots.into_iter().enumerate() {
            b.clear();
            for fi in 0..files_per_dir {
                let ext = exts[(di + fi as usize) % exts.len()];
                let name = match fi % 1000 {
                    0 => format!("wedding_2019_clip_{di}_{fi}.{ext}"),
                    1 => format!("budget_report_2026_{di}_{fi}.{ext}"),
                    2 => format!("karya_release_installer_{di}_{fi}.{ext}"),
                    _ => format!("document_archive_item_{di:03}_{fi:05}.{ext}"),
                };
                let sz = if fi % 500 == 0 { 2_500_000_000 } else { u64::from((fi % 50_000) * 1024 + 512) };
                let s = b.names.len();
                b.names.extend_from_slice(name.as_bytes());
                b.push(s, sz, 1_700_000_000 + fi, 1_700_000_000, 0);
            }
            subs.clear();
            store.apply(slot, &b, 1, &mut subs);
        }
        store.shrink();
        let mem_mb = store.memory() as f64 / (1024.0 * 1024.0);
        let area = compute_dir_area(&store);
        let drives = [SearchDrive { id: DriveId(1), connected: true, store: &store, dir_area: &area }];
        let generation = AtomicU64::new(1);

        let queries = [
            "wedding 2019",
            "*.apk",
            "\"budget report\"",
            ">1GB",
            "in:c:/project_042",
            "karya installer",
            "document_archive_item_010",
            "release",
            "*.mp4 >1GB",
            "clip_100",
        ];
        let mut times_ms = Vec::with_capacity(100);
        for round in 0..10 {
            for q in &queries {
                let t0 = Instant::now();
                let res = run_search(&drives, q, &Filter::default(), 200, &generation, 1).unwrap();
                let ms = t0.elapsed().as_secs_f64() * 1000.0;
                if round == 0 {
                    println!("  q={q:?} -> total={} top={} ({ms:.2} ms)", res.total, res.hits.len());
                }
                times_ms.push(ms);
            }
        }
        times_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let p50 = times_ms[times_ms.len() / 2];
        let p95 = times_ms[(times_ms.len() * 95) / 100];
        let p99 = times_ms[(times_ms.len() * 99) / 100];
        println!(
            "SYNTHETIC MAC BENCH: entries={} mem={mem_mb:.1} MB | p50={p50:.2} ms p95={p95:.2} ms p99={p99:.2} ms",
            store.entries()
        );
    }
}
