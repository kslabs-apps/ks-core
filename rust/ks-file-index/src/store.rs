//! The list of one drive in memory: columns instead of objects, all names in one block.
//!
//! An *entry* is a file or a folder (26 bytes and its name). A folder also has a *slot* in `dirs` (32 bytes) with the
//! sums of all below it. The one way to change a folder is [`Store::apply`]: what the disk says now against what the
//! list says; it serves the first scan, a later comparison and the watcher.

use std::collections::HashMap;

use crate::name;

pub(crate) const NONE: u32 = u32::MAX;

// Flags of one entry.
pub(crate) const DIR: u16 = 1 << 0;
pub(crate) const HIDDEN: u16 = 1 << 1;
pub(crate) const SYSTEM: u16 = 1 << 2;
pub(crate) const READ_ONLY: u16 = 1 << 3;
pub(crate) const LINK: u16 = 1 << 4;
pub(crate) const CLOUD: u16 = 1 << 5;
pub(crate) const HARD_LINK: u16 = 1 << 6;
/// The folder itself was read at least once.
pub(crate) const READ: u16 = 1 << 7;
pub(crate) const DENIED: u16 = 1 << 8;
/// The searched form follows the name in the block.
pub(crate) const FOLDED: u16 = 1 << 9;
pub(crate) const FREE: u16 = 1 << 10;
/// The size does not fit into 32 bits and stands in `big`.
pub(crate) const BIG: u16 = 1 << 11;
/// This folder begins a part of the system: left out of a search at first.
pub(crate) const SYSTEM_AREA: u16 = 1 << 12;
/// This folder begins a part that belongs to programs: found after the person's own files.
pub(crate) const LOW_AREA: u16 = 1 << 13;
/// What the disk decides; the rest is ours.
pub(crate) const FROM_DISK: u16 = DIR | HIDDEN | SYSTEM | READ_ONLY | LINK | CLOUD | HARD_LINK;

#[derive(Clone, Copy, Debug)]
pub(crate) struct Item {
    pub start: u32,
    pub len: u32,
    pub size: u64,
    pub modified: u32,
    pub created: u32,
    pub flags: u16,
}

/// What the disk says about one folder.
#[derive(Default, Debug)]
pub(crate) struct Batch {
    pub names: Vec<u8>,
    pub items: Vec<Item>,
}

impl Batch {
    pub fn clear(&mut self) {
        self.names.clear();
        self.items.clear();
    }
    pub fn name(&self, item: &Item) -> &[u8] {
        &self.names[item.start as usize..(item.start + item.len) as usize]
    }
    /// The name was appended to `names` from `start` on.
    pub fn push(&mut self, start: usize, size: u64, modified: u32, created: u32, flags: u16) {
        let len = (self.names.len() - start) as u32;
        self.items.push(Item { start: start as u32, len, size, modified, created, flags });
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct Sums {
    pub bytes: u64,
    pub files: u32,
    pub folders: u32,
}

impl Sums {
    fn add(&mut self, o: Sums) {
        self.bytes = self.bytes.wrapping_add(o.bytes);
        self.files = self.files.wrapping_add(o.files);
        self.folders = self.folders.wrapping_add(o.folders);
    }
    fn sub(&mut self, o: Sums) {
        self.bytes = self.bytes.wrapping_sub(o.bytes);
        self.files = self.files.wrapping_sub(o.files);
        self.folders = self.folders.wrapping_sub(o.folders);
    }
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct Dir {
    pub entry: u32,
    pub first: u32,
    pub sums: Sums,
    /// Never used twice; 0: free.
    pub stamp: u32,
    /// Number of the reading that was applied last: an older one that comes late is thrown away.
    pub ticket: u32,
}

/// A folder found by `apply` that can be entered.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Sub {
    pub slot: u32,
    pub stamp: u32,
    /// Index in the batch, for its name.
    pub item: u32,
    #[allow(dead_code)]
    pub new: bool,
}

#[derive(Clone, Default)]
pub(crate) struct Store {
    pub name: Vec<u32>,
    /// Slot of the folder it is in; `NONE` for a root.
    pub parent: Vec<u32>,
    pub next: Vec<u32>,
    /// Of a file; for a folder its slot.
    pub size: Vec<u32>,
    pub modified: Vec<u32>,
    pub created: Vec<u32>,
    pub flags: Vec<u16>,
    /// Length, name, and with `FOLDED` length and searched form.
    pub block: Vec<u8>,
    pub dirs: Vec<Dir>,
    pub roots: Vec<u32>,
    pub(crate) big: HashMap<u32, u64>,
    pub(crate) free_entry: Option<u32>,
    pub(crate) free_dir: Option<u32>,
    pub(crate) dead: usize,
    pub(crate) stamp: u32,
}

/// Grows by an eighth, not to the double: the lists are large and stay.
fn push<T>(v: &mut Vec<T>, value: T) {
    if v.len() == v.capacity() {
        v.reserve_exact(v.len() / 8 + 256);
    }
    v.push(value);
}

fn extend(v: &mut Vec<u8>, bytes: &[u8]) {
    if v.capacity() - v.len() < bytes.len() {
        v.reserve_exact(v.len() / 8 + bytes.len() + 4096);
    }
    v.extend_from_slice(bytes);
}

fn push_len(v: &mut Vec<u8>, mut len: usize) {
    while len >= 0x80 {
        extend(v, &[len as u8 | 0x80]);
        len >>= 7;
    }
    extend(v, &[len as u8]);
}

/// The text with a length at `at`: its start and its end.
#[inline]
fn span(block: &[u8], at: usize) -> (usize, usize) {
    let b = block[at];
    if b < 0x80 {
        return (at + 1, at + 1 + b as usize);
    }
    let (mut len, mut shift, mut i) = ((b & 0x7F) as usize, 7, at + 1);
    while block[i] >= 0x80 {
        len |= ((block[i] & 0x7F) as usize) << shift;
        shift += 7;
        i += 1;
    }
    len |= (block[i] as usize) << shift;
    (i + 1, i + 1 + len)
}

impl Store {
    pub fn entries(&self) -> usize {
        self.flags.len()
    }

    pub fn raw_name(&self, entry: u32) -> &[u8] {
        let (a, b) = span(&self.block, self.name[entry as usize] as usize);
        &self.block[a..b]
    }

    /// Where the text to search is, and whether it is in its searched form already. Otherwise it is plain ASCII.
    #[inline]
    pub fn searched(&self, entry: usize) -> (usize, usize, bool) {
        let (a, b) = span(&self.block, self.name[entry] as usize);
        if self.flags[entry] & FOLDED == 0 {
            return (a, b, false);
        }
        let (a, b) = span(&self.block, b);
        (a, b, true)
    }

    pub fn is_dir(&self, entry: u32) -> bool {
        self.flags[entry as usize] & DIR != 0
    }

    pub fn file_size(&self, entry: u32) -> u64 {
        let e = entry as usize;
        if self.flags[e] & BIG != 0 { self.big.get(&entry).copied().unwrap_or(0) } else { u64::from(self.size[e]) }
    }

    /// Of a file its size, of a folder the sum.
    #[allow(dead_code)]
    pub fn total_size(&self, entry: u32) -> u64 {
        if self.is_dir(entry) { self.dirs[self.size[entry as usize] as usize].sums.bytes } else { self.file_size(entry) }
    }

    pub fn alive(&self, slot: u32, stamp: u32) -> bool {
        stamp != 0 && self.dirs.get(slot as usize).is_some_and(|d| d.stamp == stamp)
    }

    pub fn parent_of(&self, slot: u32) -> u32 {
        self.parent[self.dirs[slot as usize].entry as usize]
    }

    /// The slots from the root down to `slot`.
    pub fn chain(&self, slot: u32) -> Vec<u32> {
        let mut chain = vec![slot];
        let mut at = self.parent_of(slot);
        while at != NONE {
            chain.push(at);
            at = self.parent_of(at);
        }
        chain.reverse();
        chain
    }

    pub fn children(&self, slot: u32) -> impl Iterator<Item = u32> + '_ {
        let mut at = self.dirs[slot as usize].first;
        std::iter::from_fn(move || {
            (at != NONE).then(|| {
                let e = at;
                at = self.next[e as usize];
                e
            })
        })
    }

    /// The folder with this name in `slot`; `loose`: capital letters and the way of storing do not matter.
    pub fn sub_folder(&self, slot: u32, wanted: &[u8], loose: bool) -> Option<u32> {
        let exact = self.children(slot).find(|&e| self.is_dir(e) && self.raw_name(e) == wanted);
        let found = exact.or_else(|| {
            if !loose {
                return None;
            }
            let wanted = name::fold(&String::from_utf8_lossy(wanted));
            self.children(slot).find(|&e| {
                let (a, b, _) = self.searched(e as usize);
                self.is_dir(e) && self.block[a..b].eq_ignore_ascii_case(wanted.as_bytes())
            })
        });
        found.map(|e| self.size[e as usize])
    }

    pub fn sums(&self) -> Sums {
        let mut all = Sums::default();
        for &r in &self.roots {
            all.add(self.dirs[r as usize].sums);
        }
        all
    }

    pub fn add_root(&mut self, place: &[u8]) -> u32 {
        let entry = self.new_entry(NONE, place, 0, 0, 0, DIR);
        let slot = self.size[entry as usize];
        self.roots.push(slot);
        slot
    }

    /// Takes a folder and everything below it out of the list.
    pub fn remove_dir(&mut self, slot: u32) {
        let entry = self.dirs[slot as usize].entry;
        let parent = self.parent[entry as usize];
        let gone = self.weight(entry);
        if parent == NONE {
            self.roots.retain(|&r| r != slot);
        } else {
            self.unlink(entry);
            self.change_sums(parent, Sums::default(), gone);
        }
        self.drop_entry(entry);
        self.tidy();
    }

    fn unlink(&mut self, entry: u32) {
        let parent = self.parent[entry as usize] as usize;
        let after = self.next[entry as usize];
        if self.dirs[parent].first == entry {
            self.dirs[parent].first = after;
        } else {
            let before = self.children(parent as u32).find(|&e| self.next[e as usize] == entry);
            if let Some(before) = before {
                self.next[before as usize] = after;
            }
        }
    }

    /// What an entry adds to the sums of the folder it is in.
    fn weight(&self, entry: u32) -> Sums {
        if self.is_dir(entry) {
            let mut s = self.dirs[self.size[entry as usize] as usize].sums;
            s.folders += 1;
            s
        } else {
            Sums { bytes: self.file_size(entry), files: 1, folders: 0 }
        }
    }

    fn change_sums(&mut self, slot: u32, plus: Sums, minus: Sums) {
        if plus == minus {
            return;
        }
        let mut at = slot;
        while at != NONE {
            let sums = &mut self.dirs[at as usize].sums;
            sums.add(plus);
            sums.sub(minus);
            at = self.parent_of(at);
        }
    }

    fn put_name(&mut self, raw: &[u8]) -> (u32, u16) {
        let at = self.block.len() as u32;
        push_len(&mut self.block, raw.len());
        extend(&mut self.block, raw);
        match name::folded_name(raw) {
            None => (at, 0),
            Some(folded) => {
                push_len(&mut self.block, folded.len());
                extend(&mut self.block, &folded);
                (at, FOLDED)
            }
        }
    }

    fn record_len(&self, entry: u32) -> usize {
        let at = self.name[entry as usize] as usize;
        let (_, mut end) = span(&self.block, at);
        if self.flags[entry as usize] & FOLDED != 0 {
            end = span(&self.block, end).1;
        }
        end - at
    }

    fn set_size(&mut self, entry: u32, size: u64) {
        let e = entry as usize;
        if self.flags[e] & BIG != 0 {
            self.big.remove(&entry);
            self.flags[e] &= !BIG;
        }
        if let Ok(small) = u32::try_from(size) {
            self.size[e] = small;
        } else {
            self.size[e] = NONE;
            self.flags[e] |= BIG;
            self.big.insert(entry, size);
        }
    }

    pub fn new_entry(&mut self, parent: u32, raw: &[u8], size: u64, modified: u32, created: u32, flags: u16) -> u32 {
        let (at, folded) = self.put_name(raw);
        let flags = flags & (FROM_DISK | READ | DENIED) | folded | self.area(parent, raw, flags);
        let entry = if let Some(e) = self.free_entry {
            let i = e as usize;
            self.free_entry = Some(self.next[i]).filter(|&n| n != NONE);
            self.name[i] = at;
            self.parent[i] = parent;
            self.next[i] = NONE;
            self.modified[i] = modified;
            self.created[i] = created;
            self.flags[i] = flags;
            e
        } else {
            push(&mut self.name, at);
            push(&mut self.parent, parent);
            push(&mut self.next, NONE);
            push(&mut self.size, 0);
            push(&mut self.modified, modified);
            push(&mut self.created, created);
            push(&mut self.flags, flags);
            (self.flags.len() - 1) as u32
        };
        if flags & DIR == 0 {
            self.set_size(entry, size);
            return entry;
        }
        self.stamp += 1;
        let dir = Dir { entry, first: NONE, sums: Sums::default(), stamp: self.stamp, ticket: 0 };
        let slot = if let Some(s) = self.free_dir {
            self.free_dir = Some(self.dirs[s as usize].first).filter(|&n| n != NONE);
            self.dirs[s as usize] = dir;
            s
        } else {
            push(&mut self.dirs, dir);
            (self.dirs.len() - 1) as u32
        };
        self.size[entry as usize] = slot;
        entry
    }

    /// Frees an entry and all below it. The caller has unlinked it and changed the sums.
    fn drop_entry(&mut self, entry: u32) {
        let mut open = vec![entry];
        while let Some(e) = open.pop() {
            let i = e as usize;
            self.dead += self.record_len(e);
            if self.flags[i] & DIR != 0 {
                let slot = self.size[i];
                open.extend(self.children(slot));
                let next = self.free_dir.unwrap_or(NONE);
                self.dirs[slot as usize] = Dir { entry: NONE, first: next, sums: Sums::default(), stamp: 0, ticket: 0 };
                self.free_dir = Some(slot);
            } else if self.flags[i] & BIG != 0 {
                self.big.remove(&e);
            }
            self.flags[i] = FREE;
            self.parent[i] = NONE;
            self.next[i] = self.free_entry.unwrap_or(NONE);
            self.free_entry = Some(e);
        }
    }

    /// Makes the block of names small again when a quarter of it is of deleted files.
    fn tidy(&mut self) {
        if self.dead < 1 << 20 || self.dead < self.block.len() / 4 {
            return;
        }
        let mut block = Vec::with_capacity(self.block.len() - self.dead + 4096);
        for e in 0..self.flags.len() {
            if self.flags[e] & FREE == 0 {
                let at = self.name[e] as usize;
                let len = self.record_len(e as u32);
                self.name[e] = block.len() as u32;
                block.extend_from_slice(&self.block[at..at + len]);
            }
        }
        self.block = block;
        self.dead = 0;
    }

    /// Gives memory back that was held for growing.
    pub fn shrink(&mut self) {
        self.tidy();
        self.name.shrink_to_fit();
        self.parent.shrink_to_fit();
        self.next.shrink_to_fit();
        self.size.shrink_to_fit();
        self.modified.shrink_to_fit();
        self.created.shrink_to_fit();
        self.flags.shrink_to_fit();
        self.block.shrink_to_fit();
        self.dirs.shrink_to_fit();
    }

    /// Bytes held in memory.
    pub fn memory(&self) -> usize {
        (self.name.capacity() + self.parent.capacity() + self.next.capacity() + self.size.capacity()) * 4
            + (self.modified.capacity() + self.created.capacity()) * 4
            + self.flags.capacity() * 2
            + self.block.capacity()
            + self.dirs.capacity() * size_of::<Dir>()
            + self.big.capacity() * 17
    }

    /// Does this folder begin a part of the system? A place that starts with `/` is on the Mac's own drive; every other
    /// place is seen from the top of its drive.
    fn area(&self, parent: u32, raw: &[u8], flags: u16) -> u16 {
        if flags & DIR == 0 || parent == NONE {
            return 0;
        }
        if flags & HIDDEN != 0 && flags & SYSTEM != 0 {
            return SYSTEM_AREA;
        }
        let hidden = if flags & HIDDEN != 0 { LOW_AREA } else { 0 };
        let mut names = vec![raw];
        let mut at = parent;
        while at != NONE {
            if names.len() > 3 {
                return hidden;
            }
            let entry = self.dirs[at as usize].entry;
            at = self.parent[entry as usize];
            names.push(self.raw_name(entry));
        }
        names.reverse();
        let own_mac = names[0].starts_with(b"/");
        let place: Vec<String> = names
            .iter()
            .flat_map(|n| n.split(|&b| b == b'/' || b == b'\\'))
            .filter(|n| !n.is_empty())
            .map(|n| String::from_utf8_lossy(n).to_ascii_lowercase())
            .filter(|s| !(s.len() == 2 && s.as_bytes()[0].is_ascii_alphabetic() && s.as_bytes()[1] == b':'))
            .collect();
        let place: Vec<&str> = place.iter().map(String::as_str).collect();
        match (own_mac, &place[..]) {
            (_, [.., ".trashes" | ".fseventsd" | ".spotlight-v100" | ".documentrevisions-v100" | ".temporaryitems"])
            | (false, ["windows" | "windows.old" | "$recycle.bin" | "system volume information" | "recovery" | "$windows.~bt" | "$windows.~ws"])
            | (true, ["system" | "library" | "private" | "usr" | "bin" | "sbin" | "dev" | "cores" | "opt"])
            | (true, ["users", _, "library" | ".trash"]) => SYSTEM_AREA,
            (false, ["program files" | "program files (x86)" | "programdata"] | ["users", _, "appdata"]) => LOW_AREA,
            _ => hidden,
        }
    }

    /// Makes the content of a folder equal to what the disk said. `None`: a later reading was applied already.
    /// Otherwise whether anything changed. `subs` gets all folders in it that can be entered.
    pub fn apply(&mut self, slot: u32, batch: &Batch, ticket: u32, subs: &mut Vec<Sub>) -> Option<bool> {
        let dir = self.dirs[slot as usize];
        if dir.ticket > ticket {
            return None;
        }
        self.dirs[slot as usize].ticket = ticket;
        let own = &mut self.flags[dir.entry as usize];
        let mut changed = *own & READ == 0 || *own & DENIED != 0;
        *own = *own & !DENIED | READ;

        let (matched, missing) = if dir.first == NONE { (Vec::new(), Vec::new()) } else { self.compare(slot, batch) };
        let (mut plus, mut minus) = (Sums::default(), Sums::default());
        for &e in &missing {
            minus.add(self.weight(e));
            self.drop_entry(e);
            changed = true;
        }
        let (mut first, mut last) = (NONE, NONE);
        for (i, item) in batch.items.iter().enumerate() {
            let known = matched.get(i).copied().unwrap_or(NONE);
            let e = if known == NONE {
                changed = true;
                let e = self.new_entry(slot, batch.name(item), item.size, item.modified, item.created, item.flags);
                plus.add(self.weight(e));
                e
            } else {
                changed |= self.update(known, item, &mut plus, &mut minus);
                known
            };
            if item.flags & (DIR | LINK | CLOUD) == DIR {
                let sub = self.size[e as usize];
                subs.push(Sub { slot: sub, stamp: self.dirs[sub as usize].stamp, item: i as u32, new: known == NONE });
            }
            if last == NONE { first = e } else { self.next[last as usize] = e }
            last = e;
        }
        if last != NONE {
            self.next[last as usize] = NONE;
        }
        self.dirs[slot as usize].first = first;
        self.change_sums(slot, plus, minus);
        if !missing.is_empty() {
            self.tidy();
        }
        Some(changed)
    }

    fn update(&mut self, entry: u32, item: &Item, plus: &mut Sums, minus: &mut Sums) -> bool {
        let e = entry as usize;
        let flags = self.flags[e] & !FROM_DISK | item.flags & FROM_DISK;
        let mut changed = flags != self.flags[e] || self.modified[e] != item.modified || self.created[e] != item.created;
        self.flags[e] = flags;
        self.modified[e] = item.modified;
        self.created[e] = item.created;
        if flags & DIR == 0 {
            let old = self.file_size(entry);
            if old != item.size {
                minus.bytes = minus.bytes.wrapping_add(old);
                plus.bytes = plus.bytes.wrapping_add(item.size);
                self.set_size(entry, item.size);
                changed = true;
            }
        }
        changed
    }

    /// For each item the entry that is the same, and the entries that no item is.
    fn compare(&self, slot: u32, batch: &Batch) -> (Vec<u32>, Vec<u32>) {
        let same_kind = |e: u32, item: &Item| (self.flags[e as usize] ^ item.flags) & DIR == 0;
        let mut matched = Vec::with_capacity(batch.items.len());
        // Nearly always nothing changed, and the disk names all in the same order as last time.
        let mut known = self.children(slot).peekable();
        for item in &batch.items {
            match known.next_if(|&e| self.raw_name(e) == batch.name(item) && same_kind(e, item)) {
                Some(e) => matched.push(e),
                None => break,
            }
        }
        let mut rest: HashMap<&[u8], u32> = HashMap::new();
        let mut missing = Vec::new();
        for e in known {
            missing.extend(rest.insert(self.raw_name(e), e));
        }
        for item in &batch.items[matched.len()..] {
            let name = batch.name(item);
            let hit = rest.get(name).copied().filter(|&e| same_kind(e, item));
            if hit.is_some() {
                rest.remove(name);
            }
            matched.push(hit.unwrap_or(NONE));
        }
        missing.extend(rest.into_values());
        (matched, missing)
    }

    pub fn set_denied(&mut self, slot: u32) -> bool {
        let own = &mut self.flags[self.dirs[slot as usize].entry as usize];
        let changed = *own & DENIED == 0;
        *own |= DENIED;
        changed
    }

    /// Folders that these readings show to have moved or got another name: gone in one place, new in another, with the
    /// same dates. They are moved with all below them, so `apply` finds them where the disk has them. The caller still
    /// reads them again: the dates are only a very good sign. Gives the slots.
    #[allow(dead_code)]
    pub fn follow_moves(&mut self, readings: &[(u32, &Batch)]) -> Vec<u32> {
        let mut gone: Vec<u32> = Vec::new();
        let mut new: Vec<(u32, &Batch, Item)> = Vec::new();
        for &(slot, batch) in readings {
            if self.dirs[slot as usize].first == NONE && batch.items.is_empty() {
                continue;
            }
            let (matched, missing) = self.compare(slot, batch);
            gone.extend(missing.into_iter().filter(|&e| self.is_dir(e)));
            let items = batch.items.iter().zip(&matched);
            new.extend(items.filter(|(i, m)| **m == NONE && i.flags & (DIR | CLOUD) == DIR).map(|(i, _)| (slot, batch, *i)));
        }
        let mut moved = Vec::new();
        for (slot, batch, item) in new {
            if item.created == 0 {
                continue;
            }
            let name = batch.name(&item);
            let fits = |e: u32| {
                self.created[e as usize] == item.created
                    && self.modified[e as usize] == item.modified
                    && (self.parent[e as usize] == slot || self.raw_name(e) == name)
                    && !self.chain(slot).contains(&self.size[e as usize])
            };
            let mut fitting = gone.iter().copied().filter(|&e| fits(e));
            // Two that fit: no guess, they are read as new.
            if let (Some(e), None) = (fitting.next(), fitting.next()) {
                gone.retain(|&g| g != e);
                self.move_dir(self.size[e as usize], slot, name);
                moved.push(self.size[e as usize]);
            }
        }
        moved
    }

    #[allow(dead_code)]
    pub fn move_dir(&mut self, slot: u32, to: u32, name: &[u8]) {
        let entry = self.dirs[slot as usize].entry;
        let weight = self.weight(entry);
        let from = self.parent[entry as usize];
        self.unlink(entry);
        self.change_sums(from, Sums::default(), weight);
        self.dead += self.record_len(entry);
        let e = entry as usize;
        let (at, folded) = self.put_name(name);
        self.name[e] = at;
        let kept = self.flags[e] & !(FOLDED | SYSTEM_AREA | LOW_AREA);
        self.flags[e] = kept | folded | self.area(to, name, kept);
        self.parent[e] = to;
        self.next[e] = self.dirs[to as usize].first;
        self.dirs[to as usize].first = entry;
        self.change_sums(to, weight, Sums::default());
    }

    /// Counts everything again, for the tests: the sums below `slot`, and whether all of them are right.
    #[cfg(test)]
    pub fn recount(&self, slot: u32) -> (Sums, bool) {
        let (mut sums, mut right) = (Sums::default(), true);
        for e in self.children(slot) {
            right &= self.parent[e as usize] == slot && self.flags[e as usize] & FREE == 0;
            if self.is_dir(e) {
                let (below, ok) = self.recount(self.size[e as usize]);
                sums.add(below);
                sums.folders += 1;
                right &= ok;
            } else {
                sums.add(Sums { bytes: self.file_size(e), files: 1, folders: 0 });
            }
        }
        (sums, right && sums == self.dirs[slot as usize].sums)
    }
}

#[cfg(test)]
#[path = "store_test.rs"]
mod tests;
