use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};

use serde::{Deserialize, Serialize};

use crate::display::{display_name, search_key, StandbyKey};
use crate::epg::Programme;
use crate::groups::{GroupVisibility, StoreError};
use crate::lang::t;
use crate::player::{locate_channel_number, ChannelPosition};
use crate::store::{
    apply_group_order, ChannelPrefs, EpgSummary, GlobalAudioDelay, ImportSummary, LastPlayed, NowNext, PlayerSettings, PlaylistStore, Reminder,
    WatchStats, MAX_CHANNEL_PREFS, MAX_RECENT,
};
use crate::vod::{
    Episode, MovieDetails, OrderedItem, SeriesDetails, VodCategory, VodItem, VodKind, VodPosition, VodResume, VodSort, VodSummary,
};
use crate::{Channel, CoreError, Group};

const JOINER: char = '\u{2060}';
const SEPARATOR: &str = " ›\u{2060} ";
const MAX_STANDBY: usize = 3;
const MAX_STATE_BYTES: u64 = 16 * 1024 * 1024;
const MAX_GROUPS: usize = 100_000;

#[derive(uniffi::Record)]
pub struct LibraryMember {
    pub id: u32,
    pub name: String,
    pub store: Arc<PlaylistStore>,
}

#[derive(uniffi::Record)]
pub struct VisibilityMember {
    pub id: u32,
    pub name: String,
    pub visibility: Arc<GroupVisibility>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Origin {
    pub playlist: u32,
    pub value: String,
}

struct Member {
    id: u32,
    label: String,
    store: Arc<PlaylistStore>,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct State {
    groups: Vec<String>,
    favorites: Vec<String>,
    recent: Vec<String>,
    last: Option<u32>,
}

impl State {
    fn read(path: &PathBuf) -> Self {
        std::fs::metadata(path)
            .ok()
            .filter(|m| m.is_file() && m.len() <= MAX_STATE_BYTES)
            .and_then(|_| std::fs::read(path).ok())
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default()
    }

    fn write(&self, path: &PathBuf) -> Result<(), CoreError> {
        let io = |e: std::io::Error| CoreError::Database { message: e.kind().to_string() };
        let json = serde_json::to_vec(self).map_err(|_| CoreError::InvalidUrl)?;
        let tmp = path.with_extension("tmp");
        let mut f = std::fs::File::create(&tmp).map_err(io)?;
        f.write_all(&json).and_then(|_| f.sync_all()).map_err(io)?;
        std::fs::rename(&tmp, path).map_err(io)
    }
}

#[derive(uniffi::Object)]
pub struct PlaylistLibrary {
    members: Vec<Member>,
    primary: usize,
    combined: bool,
    path: PathBuf,
    state: Mutex<State>,
}

#[derive(uniffi::Object)]
pub struct LibraryVisibility {
    members: Vec<(String, Arc<GroupVisibility>)>,
    primary: usize,
    combined: bool,
}

fn labels(names: Vec<(u32, String)>) -> Vec<String> {
    let mut used = HashSet::new();
    names
        .into_iter()
        .map(|(id, name)| {
            let name: String = name.chars().filter(|c| *c != JOINER).collect();
            let name = if name.trim().is_empty() { format!("Playlist {id}") } else { name.trim().to_string() };
            let label = (1..).map(|n| if n == 1 { name.clone() } else { format!("{name} ({n})") }).find(|l| !used.contains(l)).unwrap_or(name);
            used.insert(label.clone());
            label
        })
        .collect()
}

fn join(label: &str, name: &str) -> String {
    format!("{label}{SEPARATOR}{name}")
}

pub(crate) fn split_label(name: &str) -> Option<(&str, &str)> {
    name.split_once(SEPARATOR)
}

#[uniffi::export]
pub fn plain_group(name: String) -> String {
    match split_label(&name) {
        Some((_, "")) => no_group(),
        Some((_, raw)) => raw.to_string(),
        None => name,
    }
}

pub(crate) fn no_group() -> String {
    t("Ohne Gruppe", "No group")
}

fn tag(id: u32, value: &str) -> String {
    format!("{id}|{value}")
}

fn untag(value: &str) -> Option<(u32, &str)> {
    let (id, rest) = value.split_once('|')?;
    Some((id.parse().ok()?, rest))
}

fn is_name_id(id: &str) -> bool {
    id.chars().any(char::is_alphabetic)
}

fn opt(name: &str) -> Option<String> {
    (!name.is_empty()).then(|| name.to_string())
}

#[uniffi::export]
pub fn library_forget(state_path: String, playlist: u32) -> Result<(), CoreError> {
    let path = PathBuf::from(state_path);
    if !path.exists() {
        return Ok(());
    }
    let mut s = State::read(&path);
    let keep = |v: &String| untag(v).is_some_and(|(id, _)| id != playlist);
    s.groups.retain(keep);
    s.favorites.retain(keep);
    s.recent.retain(keep);
    s.last = s.last.filter(|l| *l != playlist);
    s.write(&path)
}

impl PlaylistLibrary {
    fn main(&self) -> &PlaylistStore {
        &self.members[self.primary].store
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn member(&self, id: u32) -> Option<&Member> {
        self.members.iter().find(|m| m.id == id)
    }

    fn owner<'a>(&self, value: &'a str) -> Result<(&Member, &'a str), CoreError> {
        if !self.combined {
            return Ok((&self.members[self.primary], value));
        }
        let (id, raw) = untag(value).ok_or(CoreError::InvalidUrl)?;
        Ok((self.member(id).ok_or(CoreError::InvalidUrl)?, raw))
    }

    fn group_owner<'a>(&self, name: &'a str) -> Option<(usize, &'a str)> {
        let (label, raw) = split_label(name)?;
        Some((self.members.iter().position(|m| m.label == label)?, raw))
    }

    fn own_names(&self, index: usize, names: &[String]) -> Vec<String> {
        names.iter().filter_map(|n| self.group_owner(n)).filter(|(i, _)| *i == index).map(|(_, raw)| raw.to_string()).collect()
    }

    fn split_groups(&self, groups: &[Option<String>]) -> Vec<(Vec<usize>, Vec<Option<String>>)> {
        let mut out: Vec<(Vec<usize>, Vec<Option<String>>)> = self.members.iter().map(|_| Default::default()).collect();
        for (i, g) in groups.iter().enumerate() {
            if let Some((m, raw)) = g.as_deref().and_then(|g| self.group_owner(g)) {
                out[m].0.push(i);
                out[m].1.push(opt(raw));
            }
        }
        out
    }

    fn shown_channel(&self, m: &Member, mut c: Channel) -> Channel {
        if self.combined {
            c.url = tag(m.id, &c.url);
            c.group = Some(join(&m.label, c.group.as_deref().unwrap_or_default()));
            c.tvg_id = c.tvg_id.map(|id| tag(m.id, &id));
        }
        c
    }

    fn shown_channels(&self, m: &Member, list: Vec<Channel>) -> Vec<Channel> {
        list.into_iter().map(|c| self.shown_channel(m, c)).collect()
    }

    fn shown_item(&self, m: &Member, mut it: VodItem) -> VodItem {
        if self.combined {
            it.id = tag(m.id, &it.id);
            it.url = it.url.map(|u| tag(m.id, &u));
            it.category = it.category.map(|c| join(&m.label, &c));
        }
        it
    }

    fn shown_episode(&self, m: &Member, mut e: Episode) -> Episode {
        if self.combined {
            e.id = tag(m.id, &e.id);
            e.url = tag(m.id, &e.url);
        }
        e
    }

    fn raw_item(&self, mut it: VodItem) -> Result<(&Member, VodItem), CoreError> {
        if !self.combined {
            return Ok((&self.members[self.primary], it));
        }
        let (m, id) = self.owner(&it.id)?;
        let id = id.to_string();
        it.id = id;
        it.url = it.url.as_deref().and_then(untag).filter(|(owner, _)| *owner == m.id).map(|(_, u)| u.to_string());
        it.category = it.category.as_deref().and_then(split_label).map(|(_, c)| c.to_string());
        Ok((m, it))
    }

    fn raw_episode(&self, m: &Member, mut e: Episode) -> Result<Episode, CoreError> {
        if self.combined {
            let own = |v: &str| untag(v).filter(|(id, _)| *id == m.id).map(|(_, raw)| raw.to_string()).ok_or(CoreError::InvalidUrl);
            e.id = own(&e.id)?;
            e.url = own(&e.url)?;
        }
        Ok(e)
    }

    fn collect<T>(&self, f: impl Fn(&Member) -> Result<Vec<T>, CoreError>) -> Result<Vec<T>, CoreError> {
        let mut out = Vec::new();
        for m in &self.members {
            out.extend(f(m)?);
        }
        Ok(out)
    }

    fn epg_owners(&self, tvg_id: &str) -> Vec<(&Member, String)> {
        let Some((id, raw)) = untag(tvg_id) else { return Vec::new() };
        let others = self.members.iter().filter(|m| m.id != id && is_name_id(raw));
        self.member(id).into_iter().chain(others).map(|m| (m, raw.to_string())).collect()
    }
}

#[uniffi::export]
impl PlaylistLibrary {
    #[uniffi::constructor]
    pub fn new(members: Vec<LibraryMember>, primary: u32, combined: bool, state_path: String) -> Result<Self, CoreError> {
        if members.is_empty() {
            return Err(CoreError::Database { message: t("keine Playlist", "no playlist") });
        }
        let names = labels(members.iter().map(|m| (m.id, m.name.clone())).collect());
        let members: Vec<Member> = members.into_iter().zip(names).map(|(m, label)| Member { id: m.id, label, store: m.store }).collect();
        let path = PathBuf::from(state_path);
        Ok(Self {
            primary: members.iter().position(|m| m.id == primary).unwrap_or(0),
            combined: combined && members.len() > 1,
            state: Mutex::new(if combined { State::read(&path) } else { State::default() }),
            members,
            path,
        })
    }

    pub fn is_combined(&self) -> bool {
        self.combined
    }

    pub fn origin(&self, value: String) -> Result<Origin, CoreError> {
        let (m, raw) = self.owner(&value)?;
        Ok(Origin { playlist: m.id, value: raw.to_string() })
    }

    pub fn summary(&self) -> Result<Option<ImportSummary>, CoreError> {
        if !self.combined {
            return self.main().summary();
        }
        let mut sum: Option<ImportSummary> = None;
        for m in &self.members {
            let Some(s) = m.store.summary()? else { continue };
            sum = Some(match sum {
                None => s,
                Some(a) => ImportSummary {
                    live_channels: a.live_channels.saturating_add(s.live_channels),
                    groups: a.groups.saturating_add(s.groups),
                    vod_entries: a.vod_entries.saturating_add(s.vod_entries),
                    skipped_entries: a.skipped_entries.saturating_add(s.skipped_entries),
                    truncated: a.truncated || s.truncated,
                    via_xtream_api: a.via_xtream_api && s.via_xtream_api,
                    imported_at_unix: a.imported_at_unix.min(s.imported_at_unix),
                    epg_urls: Vec::new(),
                },
            });
        }
        Ok(sum)
    }

    pub fn groups(&self) -> Result<Vec<Group>, CoreError> {
        if !self.combined {
            return self.main().groups();
        }
        let all = self.collect(|m| {
            Ok(m.store
                .groups()?
                .into_iter()
                .map(|g| Group { name: Some(join(&m.label, g.name.as_deref().unwrap_or_default())), channel_count: g.channel_count })
                .collect())
        })?;
        let order: Vec<String> = {
            let s = self.lock();
            s.groups.iter().filter_map(|k| untag(k)).filter_map(|(id, raw)| self.member(id).map(|m| join(&m.label, raw))).collect()
        };
        Ok(apply_group_order(all, &order))
    }

    pub fn set_group_order(&self, order: Vec<String>) -> Result<(), CoreError> {
        if !self.combined {
            return self.main().set_group_order(order);
        }
        let mut s = self.lock();
        s.groups = order.iter().take(MAX_GROUPS).filter_map(|n| self.group_owner(n)).map(|(i, raw)| tag(self.members[i].id, raw)).collect();
        s.write(&self.path)
    }

    pub fn channels(&self, group: Option<String>, offset: u32, limit: u32) -> Result<Vec<Channel>, CoreError> {
        if !self.combined {
            return self.main().channels(group, offset, limit);
        }
        let Some((i, raw)) = group.as_deref().and_then(|g| self.group_owner(g)) else { return Ok(Vec::new()) };
        let m = &self.members[i];
        Ok(self.shown_channels(m, m.store.channels(opt(raw), offset, limit)?))
    }

    pub fn channel_prefs(&self, url: String) -> Result<ChannelPrefs, CoreError> {
        let (m, raw) = self.owner(&url)?;
        m.store.channel_prefs(raw.to_string())
    }

    pub fn set_channel_prefs(&self, url: String, prefs: ChannelPrefs) -> Result<(), CoreError> {
        let (m, raw) = self.owner(&url)?;
        m.store.set_channel_prefs(raw.to_string(), prefs)
    }

    pub fn reorder_favorites(&self, urls: Vec<String>) -> Result<(), CoreError> {
        if !self.combined {
            return self.main().reorder_favorites(urls);
        }
        for (m, raw) in self.by_member(&urls) {
            m.store.reorder_favorites(raw)?;
        }
        let mut s = self.lock();
        s.favorites = urls.into_iter().take(MAX_CHANNEL_PREFS as usize).filter(|u| self.owner(u).is_ok()).collect();
        s.write(&self.path)
    }

    pub fn remove_favorites(&self, urls: Vec<String>) -> Result<u32, CoreError> {
        if !self.combined {
            return self.main().remove_favorites(urls);
        }
        let mut n = 0;
        for (m, raw) in self.by_member(&urls) {
            n += m.store.remove_favorites(raw)?;
        }
        Ok(n)
    }

    pub fn favorites(&self) -> Result<Vec<Channel>, CoreError> {
        if !self.combined {
            return self.main().favorites();
        }
        let mut all = self.collect(|m| Ok(self.shown_channels(m, m.store.favorites()?)))?;
        let s = self.lock();
        let position: HashMap<&str, usize> = s.favorites.iter().enumerate().map(|(i, u)| (u.as_str(), i)).collect();
        all.sort_by_key(|c| position.get(c.url.as_str()).copied().unwrap_or(usize::MAX));
        Ok(all)
    }

    pub fn favorites_count(&self) -> Result<u32, CoreError> {
        if !self.combined {
            return self.main().favorites_count();
        }
        self.members.iter().map(|m| m.store.favorites_count()).sum()
    }

    pub fn add_recent(&self, url: String) -> Result<(), CoreError> {
        let (m, raw) = self.owner(&url)?;
        m.store.add_recent(raw.to_string())?;
        if self.combined {
            let mut s = self.lock();
            s.recent.retain(|u| *u != url);
            s.recent.insert(0, url);
            s.recent.truncate(MAX_RECENT as usize * self.members.len());
            let _ = s.write(&self.path);
        }
        Ok(())
    }

    pub fn recent_channels(&self) -> Result<Vec<Channel>, CoreError> {
        if !self.combined {
            return self.main().recent_channels();
        }
        let mut lists = Vec::new();
        for m in &self.members {
            lists.push(self.shown_channels(m, m.store.recent_channels()?).into_iter().peekable());
        }
        let s = self.lock();
        let rank = |c: &Channel| s.recent.iter().position(|u| *u == c.url).map_or(0, |i| i + 1);
        let mut out = Vec::new();
        while out.len() < MAX_RECENT as usize {
            let next = lists.iter_mut().filter_map(|l| l.peek().map(rank).map(|r| (r, l))).min_by_key(|(r, _)| *r);
            let Some(c) = next.and_then(|(_, l)| l.next()) else { break };
            out.push(c);
        }
        Ok(out)
    }

    pub fn recent_count(&self) -> Result<u32, CoreError> {
        if !self.combined {
            return self.main().recent_count();
        }
        let n: u32 = self.members.iter().map(|m| m.store.recent_count()).sum::<Result<u32, CoreError>>()?;
        Ok(n.min(MAX_RECENT))
    }

    pub fn clear_recent(&self) -> Result<(), CoreError> {
        if !self.combined {
            return self.main().clear_recent();
        }
        for m in &self.members {
            m.store.clear_recent()?;
        }
        let mut s = self.lock();
        s.recent.clear();
        s.write(&self.path)
    }

    pub fn channel_by_url(&self, url: String) -> Result<Option<Channel>, CoreError> {
        let (m, raw) = self.owner(&url)?;
        Ok(m.store.channel_by_url(raw.to_string())?.map(|c| self.shown_channel(m, c)))
    }

    pub fn player_settings(&self) -> Result<PlayerSettings, CoreError> {
        self.main().player_settings()
    }

    pub fn set_player_settings(&self, s: PlayerSettings) -> Result<(), CoreError> {
        self.main().set_player_settings(s)
    }

    pub fn global_audio_delay(&self) -> Result<GlobalAudioDelay, CoreError> {
        self.main().global_audio_delay()
    }

    pub fn set_global_audio_delay(&self, d: GlobalAudioDelay) -> Result<(), CoreError> {
        self.main().set_global_audio_delay(d)
    }

    pub fn last_played(&self) -> Result<Option<LastPlayed>, CoreError> {
        if !self.combined {
            return self.main().last_played();
        }
        let last = self.lock().last;
        let m = last.and_then(|id| self.member(id)).unwrap_or(&self.members[self.primary]);
        Ok(m.store.last_played()?.map(|l| LastPlayed {
            url: tag(m.id, &l.url),
            group: Some(join(&m.label, l.group.as_deref().unwrap_or_default())),
            from_favorites: l.from_favorites,
        }))
    }

    pub fn set_last_played(&self, last: LastPlayed) -> Result<(), CoreError> {
        if !self.combined {
            return self.main().set_last_played(last);
        }
        let (m, raw) = self.owner(&last.url)?;
        let group = last.group.as_deref().and_then(split_label).and_then(|(_, g)| opt(g));
        m.store.set_last_played(LastPlayed { url: raw.to_string(), group, from_favorites: last.from_favorites })?;
        let mut s = self.lock();
        if s.last != Some(m.id) {
            s.last = Some(m.id);
            s.write(&self.path)?;
        }
        Ok(())
    }

    pub fn archive_days(&self, urls: Vec<String>) -> Result<Vec<u32>, CoreError> {
        if !self.combined {
            return self.main().archive_days(urls);
        }
        let mut out = vec![0; urls.len()];
        for m in &self.members {
            let (at, raw): (Vec<usize>, Vec<String>) = urls
                .iter()
                .enumerate()
                .filter_map(|(i, u)| self.owner(u).ok().filter(|(o, _)| o.id == m.id).map(|(_, raw)| (i, raw.to_string())))
                .unzip();
            for (i, days) in at.into_iter().zip(m.store.archive_days(raw)?) {
                out[i] = days;
            }
        }
        Ok(out)
    }

    pub fn catchup_urls(&self, url: String, start_unix: i64, stop_unix: i64, fallback_offset_secs: i32) -> Result<Vec<String>, CoreError> {
        let (m, raw) = self.owner(&url)?;
        let urls = m.store.catchup_urls(raw.to_string(), start_unix, stop_unix, fallback_offset_secs)?;
        Ok(if self.combined { urls.iter().map(|u| tag(m.id, u)).collect() } else { urls })
    }

    pub fn epg_source_url(&self) -> Result<Option<String>, CoreError> {
        self.main().epg_source_url()
    }

    pub fn set_epg_source_url(&self, url: Option<String>) -> Result<(), CoreError> {
        if !self.combined {
            return self.main().set_epg_source_url(url);
        }
        self.members.iter().try_for_each(|m| m.store.set_epg_source_url(url.clone()))
    }

    pub fn epg_summary(&self) -> Result<Option<EpgSummary>, CoreError> {
        if !self.combined {
            return self.main().epg_summary();
        }
        let mut sum: Option<EpgSummary> = None;
        for m in &self.members {
            let Some(s) = m.store.epg_summary()? else { continue };
            sum = Some(match sum {
                None => s,
                Some(a) => EpgSummary {
                    programmes: a.programmes.saturating_add(s.programmes),
                    channels: a.channels.saturating_add(s.channels),
                    imported_at_unix: a.imported_at_unix.min(s.imported_at_unix),
                    invalid: a.invalid.saturating_add(s.invalid),
                    truncated: a.truncated || s.truncated,
                    source: if a.source == s.source { a.source } else { format!("{}, {}", a.source, s.source) },
                    note: a.note.or(s.note),
                },
            });
        }
        Ok(sum)
    }

    pub fn now_next(&self, tvg_ids: Vec<String>, now: i64) -> Result<Vec<NowNext>, CoreError> {
        if !self.combined {
            return self.main().now_next(tvg_ids, now);
        }
        let mut out: Vec<NowNext> = tvg_ids.iter().map(|id| NowNext { tvg_id: id.clone(), current: None, next: None }).collect();
        let owners: Vec<Vec<(&Member, String)>> = tvg_ids.iter().map(|id| self.epg_owners(id)).collect();
        for round in 0..self.members.len() {
            for m in &self.members {
                let (at, ids): (Vec<usize>, Vec<String>) = owners
                    .iter()
                    .enumerate()
                    .filter(|(i, _)| out[*i].current.is_none() && out[*i].next.is_none())
                    .filter_map(|(i, o)| o.get(round).filter(|(owner, _)| owner.id == m.id).map(|(_, raw)| (i, raw.clone())))
                    .unzip();
                if ids.is_empty() {
                    continue;
                }
                for (i, found) in at.into_iter().zip(m.store.now_next(ids, now)?) {
                    out[i].current = found.current;
                    out[i].next = found.next;
                }
            }
        }
        Ok(out)
    }

    pub fn programmes(&self, tvg_id: String, from: i64, to: i64) -> Result<Vec<Programme>, CoreError> {
        if !self.combined {
            return self.main().programmes(tvg_id, from, to);
        }
        for (m, raw) in self.epg_owners(&tvg_id) {
            let list = m.store.programmes(raw, from, to)?;
            if !list.is_empty() {
                return Ok(list);
            }
        }
        Ok(Vec::new())
    }

    pub fn find_channel(&self, query: String, groups: Vec<Option<String>>) -> Result<Option<ChannelPosition>, CoreError> {
        if !self.combined {
            return self.main().find_channel(query, groups);
        }
        let mut best: Option<(u8, ChannelPosition)> = None;
        for (m, (at, own)) in self.members.iter().zip(self.split_groups(&groups)) {
            let Some((rank, pos)) = m.store.find_ranked(&query, &own)? else { continue };
            let pos = ChannelPosition { group_index: at[pos.group_index as usize] as u32, index: pos.index };
            if best.as_ref().is_none_or(|(r, p)| (rank, pos.group_index) < (*r, p.group_index)) {
                best = Some((rank, pos));
            }
        }
        Ok(best.map(|b| b.1))
    }

    pub fn search_channels(&self, query: String, hidden: Vec<String>, limit: u32) -> Result<Vec<Channel>, CoreError> {
        if !self.combined {
            return self.main().search_channels(query, hidden, limit);
        }
        let mut all = Vec::new();
        for (i, m) in self.members.iter().enumerate() {
            all.extend(self.shown_channels(m, m.store.search_channels(query.clone(), self.own_names(i, &hidden), limit)?));
        }
        let key: String = search_key(&query).chars().take(64).collect();
        all.sort_by_key(|c| !search_key(&c.name).starts_with(&key));
        all.truncate(limit as usize);
        Ok(all)
    }

    pub fn standby_channels(&self, url: String, hidden: Vec<String>) -> Result<Vec<Channel>, CoreError> {
        let (owner, raw) = self.owner(&url)?;
        let Some(channel) = owner.store.channel_by_url(raw.to_string())?.filter(|_| self.combined) else { return Ok(Vec::new()) };
        let key = StandbyKey::new(&channel.name);
        let tags = display_name(channel.name.clone()).tags;
        let open = !owner.store.channel_protected(raw.to_string());
        let mut all = Vec::new();
        for (i, m) in self.members.iter().enumerate().filter(|(_, m)| m.id != owner.id) {
            let found = m.store.pick_channels(&self.own_names(i, &hidden), MAX_STANDBY, |name| {
                key.same_channel(&StandbyKey::new(name)).then(|| display_name(name.to_string()).tags == tags)
            })?;
            all.extend(self.shown_channels(m, found.into_iter().filter(|c| !open || !m.store.channel_protected(c.url.clone())).collect()));
        }
        all.truncate(MAX_STANDBY);
        Ok(all)
    }

    pub fn locate_number(&self, number: u32, groups: Vec<Option<String>>, counts: Vec<u32>) -> Result<Option<ChannelPosition>, CoreError> {
        if !self.combined {
            return self.main().locate_number(number, groups, counts);
        }
        let mut own_number: Option<ChannelPosition> = None;
        for (m, (at, own)) in self.members.iter().zip(self.split_groups(&groups)) {
            let Some(pos) = m.store.locate_own(number, &own)? else { continue };
            let pos = ChannelPosition { group_index: at[pos.group_index as usize] as u32, index: pos.index };
            if own_number.is_none_or(|p| pos.group_index < p.group_index) {
                own_number = Some(pos);
            }
        }
        if own_number.is_some() {
            return Ok(own_number);
        }
        let Some(pos) = locate_channel_number(counts, number) else { return Ok(None) };
        let group = groups.get(pos.group_index as usize).and_then(|g| g.as_deref()).and_then(|g| self.group_owner(g));
        let Some((i, raw)) = group else { return Ok(None) };
        Ok(self.members[i].store.number_at(&opt(raw), pos.index)?.is_none().then_some(pos))
    }

    pub fn add_reminder(&self, mut r: Reminder) -> Result<bool, CoreError> {
        let url = r.url.clone();
        let (m, raw) = self.owner(&url)?;
        r.url = raw.to_string();
        m.store.add_reminder(r)
    }

    pub fn remove_reminder(&self, url: String, start: i64) -> Result<(), CoreError> {
        let (m, raw) = self.owner(&url)?;
        m.store.remove_reminder(raw.to_string(), start)
    }

    pub fn reminders(&self) -> Result<Vec<Reminder>, CoreError> {
        if !self.combined {
            return self.main().reminders();
        }
        self.tagged_reminders(|s| s.reminders())
    }

    pub fn take_due_reminders(&self, now_unix: i64, lead_secs: u32) -> Result<Vec<Reminder>, CoreError> {
        if !self.combined {
            return self.main().take_due_reminders(now_unix, lead_secs);
        }
        self.tagged_reminders(|s| s.take_due_reminders(now_unix, lead_secs))
    }

    pub fn add_watch_time(&self, day: i64, channel: String, secs: u32) -> Result<(), CoreError> {
        if self.combined && crate::pin::generation().is_some() {
            for m in &self.members {
                if m.store.name_is_protected(&channel)? {
                    return Ok(());
                }
            }
        }
        self.main().add_watch_time(day, channel, secs)
    }

    pub fn watch_stats(&self, day: i64) -> Result<WatchStats, CoreError> {
        if !self.combined {
            return self.main().watch_stats(day);
        }
        let hidden = if crate::pin::filtering() { self.collect(|m| m.store.protected_names())? } else { Vec::new() };
        let mut today_secs = 0;
        for m in &self.members {
            today_secs += m.store.watch_stats_without(day, &hidden)?.today_secs;
        }
        Ok(WatchStats { today_secs, favourite: self.main().watch_stats_without(day, &hidden)?.favourite })
    }

    pub fn vod_category_protected(&self, kind: VodKind, name: Option<String>) -> bool {
        if !self.combined {
            return self.main().vod_category_protected(kind, name);
        }
        let Some(name) = name else { return false };
        self.group_owner(&name).is_none_or(|(i, raw)| self.members[i].store.vod_category_protected(kind, opt(raw)))
    }

    pub fn set_vod_category_protected(&self, kind: VodKind, name: String, protect: bool) -> Result<bool, CoreError> {
        if !self.combined {
            return self.main().set_vod_category_protected(kind, name, protect);
        }
        let Some((i, raw)) = self.group_owner(&name) else { return Ok(false) };
        self.members[i].store.set_vod_category_protected(kind, raw.to_string(), protect)
    }

    pub fn protected_vod_categories(&self, kind: VodKind) -> Result<Vec<String>, CoreError> {
        if !self.combined {
            return self.main().protected_vod_categories(kind);
        }
        self.collect(|m| Ok(m.store.protected_vod_categories(kind)?.iter().map(|n| join(&m.label, n)).collect()))
    }

    pub fn group_protected(&self, name: Option<String>) -> bool {
        if !self.combined {
            return self.main().group_protected(name);
        }
        name.as_deref().and_then(|n| self.group_owner(n)).is_none_or(|(i, raw)| self.members[i].store.group_protected(opt(raw)))
    }

    pub fn set_group_protected(&self, name: Option<String>, protect: bool) -> Result<bool, CoreError> {
        if !self.combined {
            return self.main().set_group_protected(name, protect);
        }
        let Some((i, raw)) = name.as_deref().and_then(|n| self.group_owner(n)) else { return Ok(false) };
        self.members[i].store.set_group_protected(opt(raw), protect)
    }

    pub fn protected_group_names(&self) -> Result<Vec<String>, CoreError> {
        if !self.combined {
            return self.main().protected_group_names();
        }
        self.collect(|m| Ok(m.store.protected_group_names()?.iter().map(|n| join(&m.label, n)).collect()))
    }

    pub fn channel_protected(&self, url: String) -> bool {
        self.owner(&url).map_or(true, |(m, raw)| m.store.channel_protected(raw.to_string()))
    }

    pub fn set_channel_protected(&self, url: String, protect: bool) -> Result<bool, CoreError> {
        let (m, raw) = self.owner(&url)?;
        m.store.set_channel_protected(raw.to_string(), protect)
    }

    pub fn vod_summary(&self) -> Result<Option<VodSummary>, CoreError> {
        if !self.combined {
            return self.main().vod_summary();
        }
        let mut sum: Option<VodSummary> = None;
        for m in &self.members {
            let Some(s) = m.store.vod_summary()? else { continue };
            sum = Some(match sum {
                None => s,
                Some(a) => VodSummary {
                    movies: a.movies.saturating_add(s.movies),
                    series: a.series.saturating_add(s.series),
                    movie_categories: a.movie_categories.saturating_add(s.movie_categories),
                    series_categories: a.series_categories.saturating_add(s.series_categories),
                    skipped: a.skipped.saturating_add(s.skipped),
                    truncated: a.truncated || s.truncated,
                    imported_at_unix: a.imported_at_unix.min(s.imported_at_unix),
                    note: a.note.or(s.note),
                },
            });
        }
        Ok(sum)
    }

    pub fn vod_categories(&self, kind: VodKind) -> Result<Vec<VodCategory>, CoreError> {
        if !self.combined {
            return self.main().vod_categories(kind);
        }
        self.collect(|m| {
            Ok(m.store.vod_categories(kind)?.into_iter().map(|c| VodCategory { name: join(&m.label, &c.name), count: c.count }).collect())
        })
    }

    pub fn vod_items(
        &self,
        kind: VodKind,
        category: Option<String>,
        hidden: Vec<String>,
        sort: VodSort,
        offset: u32,
        limit: u32,
    ) -> Result<Vec<VodItem>, CoreError> {
        if !self.combined {
            return self.main().vod_items(kind, category, hidden, sort, offset, limit);
        }
        if let Some(category) = category {
            let Some((i, raw)) = self.group_owner(&category) else { return Ok(Vec::new()) };
            let m = &self.members[i];
            let items = m.store.vod_items(kind, Some(raw.to_string()), Vec::new(), sort, offset, limit)?;
            return Ok(items.into_iter().map(|it| self.shown_item(m, it)).collect());
        }
        let limit = limit.min(5_000);
        let end = offset.saturating_add(limit);
        let mut lists = Vec::new();
        for (i, m) in self.members.iter().enumerate() {
            lists.push(m.store.vod_order(kind, self.own_names(i, &hidden), sort, end)?.into_iter().peekable());
        }
        let mut picked: Vec<(usize, i64)> = Vec::new();
        for n in 0..end {
            let mut best: Option<(usize, &OrderedItem)> = None;
            for (i, l) in lists.iter_mut().enumerate() {
                if let Some(head) = l.peek() {
                    if best.is_none_or(|(_, b)| head.compare(b) == Ordering::Less) {
                        best = Some((i, head));
                    }
                }
            }
            let Some((i, _)) = best else { break };
            let Some(item) = lists[i].next() else { break };
            if n >= offset {
                picked.push((i, item.row));
            }
        }
        let mut found: HashMap<(usize, i64), VodItem> = HashMap::new();
        for (i, m) in self.members.iter().enumerate() {
            let rows: Vec<i64> = picked.iter().filter(|p| p.0 == i).map(|p| p.1).collect();
            found.extend(m.store.vod_by_rows(&rows)?.into_iter().map(|(row, it)| ((i, row), self.shown_item(m, it))));
        }
        Ok(picked.iter().filter_map(|p| found.remove(p)).collect())
    }

    pub fn vod_sort(&self, kind: VodKind) -> VodSort {
        self.main().vod_sort(kind)
    }

    pub fn set_vod_sort(&self, kind: VodKind, sort: VodSort) -> Result<(), CoreError> {
        self.main().set_vod_sort(kind, sort)
    }

    pub fn vod_search(&self, kind: VodKind, query: String, category: Option<String>, hidden: Vec<String>, limit: u32) -> Result<Vec<VodItem>, CoreError> {
        if !self.combined {
            return self.main().vod_search(kind, query, category, hidden, limit);
        }
        if let Some(category) = category {
            let Some((i, raw)) = self.group_owner(&category) else { return Ok(Vec::new()) };
            let m = &self.members[i];
            let items = m.store.vod_search(kind, query, Some(raw.to_string()), Vec::new(), limit)?;
            return Ok(items.into_iter().map(|it| self.shown_item(m, it)).collect());
        }
        let mut all = Vec::new();
        for (i, m) in self.members.iter().enumerate() {
            let items = m.store.vod_search(kind, query.clone(), None, self.own_names(i, &hidden), limit)?;
            all.extend(items.into_iter().map(|it| self.shown_item(m, it)));
        }
        let key: String = search_key(&query).chars().take(64).collect();
        all.sort_by_key(|it| !search_key(&it.name).starts_with(&key));
        all.truncate(limit as usize);
        Ok(all)
    }

    pub fn vod_set_favorite(&self, item: VodItem, favorite: bool) -> Result<(), CoreError> {
        let (m, item) = self.raw_item(item)?;
        m.store.vod_set_favorite(item, favorite)
    }

    pub fn vod_favorites(&self, kind: VodKind) -> Result<Vec<VodItem>, CoreError> {
        if !self.combined {
            return self.main().vod_favorites(kind);
        }
        let mut all = self.collect(|m| Ok(m.store.vod_favorites_at(kind)?.into_iter().map(|(at, it)| (at, self.shown_item(m, it))).collect()))?;
        all.sort_by_key(|(at, _)| std::cmp::Reverse(*at));
        Ok(all.into_iter().map(|(_, it)| it).collect())
    }

    pub fn vod_is_favorite(&self, kind: VodKind, id: String) -> Result<bool, CoreError> {
        let (m, raw) = self.owner(&id)?;
        m.store.vod_is_favorite(kind, raw.to_string())
    }

    pub fn vod_save_progress(
        &self,
        item: VodItem,
        episode: Option<Episode>,
        position_ms: u64,
        duration_ms: u64,
        next: Option<Episode>,
    ) -> Result<(), CoreError> {
        let (m, item) = self.raw_item(item)?;
        let episode = episode.map(|e| self.raw_episode(m, e)).transpose()?;
        let next = next.map(|e| self.raw_episode(m, e)).transpose()?;
        m.store.vod_save_progress(item, episode, position_ms, duration_ms, next)
    }

    pub fn vod_positions(&self, keys: Vec<String>) -> Result<Vec<VodPosition>, CoreError> {
        if !self.combined {
            return self.main().vod_positions(keys);
        }
        let split = |k: &str| -> Option<(u32, String, String)> {
            let (kind, value) = k.split_once(':')?;
            let (id, raw) = untag(value)?;
            Some((id, format!("{kind}:{raw}"), k.to_string()))
        };
        self.collect(|m| {
            let own: HashMap<String, String> =
                keys.iter().filter_map(|k| split(k)).filter(|(id, _, _)| *id == m.id).map(|(_, raw, key)| (raw, key)).collect();
            let found = m.store.vod_positions(own.keys().cloned().collect())?;
            Ok(found.into_iter().filter_map(|p| own.get(&p.key).map(|key| VodPosition { key: key.clone(), ..p })).collect())
        })
    }

    pub fn vod_continue(&self, limit: u32) -> Result<Vec<VodResume>, CoreError> {
        if !self.combined {
            return self.main().vod_continue(limit);
        }
        let mut all = self.collect(|m| {
            Ok(m.store
                .vod_continue_at(limit)?
                .into_iter()
                .map(|(at, r)| {
                    let shown = VodResume { item: self.shown_item(m, r.item), episode: r.episode.map(|e| self.shown_episode(m, e)), ..r };
                    (at, shown)
                })
                .collect())
        })?;
        all.sort_by_key(|(at, _)| std::cmp::Reverse(*at));
        all.truncate(limit as usize);
        Ok(all.into_iter().map(|(_, r)| r).collect())
    }

    pub fn vod_forget_progress(&self, kind: VodKind, id: String) -> Result<(), CoreError> {
        let (m, raw) = self.owner(&id)?;
        m.store.vod_forget_progress(kind, raw.to_string())
    }

    pub fn movie_details(&self, id: String, playlist_url: String) -> Result<MovieDetails, CoreError> {
        let (m, raw) = self.owner(&id)?;
        let mut d = crate::vod::vod_movie_details(playlist_url, raw.to_string())?;
        if self.combined {
            d.url = tag(m.id, &d.url);
        }
        Ok(d)
    }

    pub fn series_details(&self, id: String, playlist_url: String) -> Result<SeriesDetails, CoreError> {
        let (m, raw) = self.owner(&id)?;
        let mut d = crate::vod::vod_series_details(playlist_url, raw.to_string())?;
        for s in &mut d.seasons {
            s.episodes = std::mem::take(&mut s.episodes).into_iter().map(|e| self.shown_episode(m, e)).collect();
        }
        Ok(d)
    }
}

impl PlaylistLibrary {
    fn by_member(&self, urls: &[String]) -> Vec<(&Member, Vec<String>)> {
        self.members
            .iter()
            .map(|m| (m, urls.iter().filter_map(|u| self.owner(u).ok()).filter(|(o, _)| o.id == m.id).map(|(_, raw)| raw.to_string()).collect::<Vec<_>>()))
            .filter(|(_, raw)| !raw.is_empty())
            .collect()
    }

    fn tagged_reminders(&self, f: impl Fn(&PlaylistStore) -> Result<Vec<Reminder>, CoreError>) -> Result<Vec<Reminder>, CoreError> {
        let mut all = self.collect(|m| Ok(f(&m.store)?.into_iter().map(|r| Reminder { url: tag(m.id, &r.url), ..r }).collect()))?;
        all.sort_by_key(|r| r.start);
        Ok(all)
    }
}

#[uniffi::export]
impl LibraryVisibility {
    #[uniffi::constructor]
    pub fn new(members: Vec<VisibilityMember>, primary: u32, combined: bool) -> Result<Self, StoreError> {
        if members.is_empty() {
            return Err(StoreError::Io { message: t("keine Playlist", "no playlist") });
        }
        let names = labels(members.iter().map(|m| (m.id, m.name.clone())).collect());
        Ok(Self {
            primary: members.iter().position(|m| m.id == primary).unwrap_or(0),
            combined: combined && members.len() > 1,
            members: names.into_iter().zip(members.into_iter().map(|m| m.visibility)).collect(),
        })
    }

    pub fn hidden_groups(&self) -> Vec<String> {
        if !self.combined {
            return self.members[self.primary].1.hidden_groups();
        }
        self.members.iter().flat_map(|(label, v)| v.hidden_groups().into_iter().map(|g| join(label, &g)).collect::<Vec<_>>()).collect()
    }

    pub fn set_hidden_many(&self, groups: Vec<Option<String>>, hidden: bool) -> Result<(), StoreError> {
        if !self.combined {
            return self.members[self.primary].1.set_hidden_many(groups, hidden);
        }
        for (label, v) in &self.members {
            let own: Vec<Option<String>> =
                groups.iter().flatten().filter_map(|g| split_label(g)).filter(|(l, _)| l == label).map(|(_, raw)| opt(raw)).collect();
            if !own.is_empty() {
                v.set_hidden_many(own, hidden)?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests;
