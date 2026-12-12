//! Easter Egg „Sternenfänger“: Mit einem Korb fallende Sterne fangen, Meteoren ausweichen.
//! Spiellogik im Rust-Kern; die App zeichnet nur und meldet die Richtung (◀ / ▶).
//! Koordinaten: Spielfeld 0..1 in beiden Richtungen, y wächst nach unten.

use std::sync::Mutex;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ItemKind {
    /// +1 Punkt
    Star,
    /// +5 Punkte, selten
    Gold,
    /// kostet ein Leben
    Meteor,
}

/// Ereignisse eines Schritts (für Töne).
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum GameEvent {
    Star,
    Gold,
    Hit,
    Over,
    Start,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct GameItem {
    pub kind: ItemKind,
    pub x: f32,
    pub y: f32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct GameView {
    /// Mitte des Korbs
    pub basket_x: f32,
    pub basket_w: f32,
    pub basket_y: f32,
    pub items: Vec<GameItem>,
    pub score: u32,
    pub lives: u8,
    pub level: u32,
    pub over: bool,
    /// Was in diesem Schritt passiert ist (meist leer).
    pub events: Vec<GameEvent>,
}

const BASKET_W: f32 = 0.16;
const BASKET_Y: f32 = 0.9;
const BASKET_SPEED: f32 = 1.3; // Feldbreiten pro Sekunde
const ITEM_R: f32 = 0.025;
const MAX_ITEMS: usize = 40;
const START_LIVES: u8 = 3;
/// Größter Zeitschritt: Ein hängender Frame darf keinen Sprung verursachen.
const MAX_DT_MS: u32 = 100;

struct State {
    rng: u64,
    basket_x: f32,
    items: Vec<GameItem>,
    score: u32,
    lives: u8,
    over: bool,
    spawn_in: f32,
    events: Vec<GameEvent>,
}

impl State {
    fn new(seed: u64) -> Self {
        Self { rng: seed | 1, basket_x: 0.5, items: Vec::new(), score: 0, lives: START_LIVES, over: false, spawn_in: 0.5, events: vec![GameEvent::Start] }
    }

    /// xorshift64*: reicht für ein Spiel, kein Kryptozweck.
    fn rand(&mut self) -> f32 {
        self.rng ^= self.rng >> 12;
        self.rng ^= self.rng << 25;
        self.rng ^= self.rng >> 27;
        let v = self.rng.wrapping_mul(0x2545_F491_4F6C_DD1D);
        (v >> 40) as f32 / (1u64 << 24) as f32
    }

    fn level(&self) -> u32 {
        (self.score / 15).min(20)
    }

    fn fall_speed(&self) -> f32 {
        0.25 + 0.04 * self.level() as f32
    }

    fn step(&mut self, dt_ms: u32, dir: i8) {
        if self.over {
            return;
        }
        let dt = dt_ms.min(MAX_DT_MS) as f32 / 1000.0;
        let dir = dir.signum() as f32;
        let half = BASKET_W / 2.0;
        self.basket_x = (self.basket_x + dir * BASKET_SPEED * dt).clamp(half, 1.0 - half);

        self.spawn_in -= dt;
        if self.spawn_in <= 0.0 && self.items.len() < MAX_ITEMS {
            let r = self.rand();
            let meteor_share = 0.25 + 0.015 * self.level() as f32;
            let kind = if r < 0.07 {
                ItemKind::Gold
            } else if r < 0.07 + meteor_share {
                ItemKind::Meteor
            } else {
                ItemKind::Star
            };
            let x = ITEM_R + self.rand() * (1.0 - 2.0 * ITEM_R);
            self.items.push(GameItem { kind, x, y: -ITEM_R });
            self.spawn_in = (0.9 - 0.03 * self.level() as f32).max(0.35) * (0.6 + 0.8 * self.rand());
        }

        let speed = self.fall_speed();
        let (bx, mut score, mut lives) = (self.basket_x, self.score, self.lives);
        let events = &mut self.events;
        self.items.retain_mut(|it| {
            let mult = if it.kind == ItemKind::Meteor { 1.25 } else { 1.0 };
            it.y += speed * mult * dt;
            let caught = (it.y - BASKET_Y).abs() < ITEM_R * 1.5 && (it.x - bx).abs() < half + ITEM_R * 0.5;
            if caught {
                let ev = match it.kind {
                    ItemKind::Star => { score = score.saturating_add(1); GameEvent::Star }
                    ItemKind::Gold => { score = score.saturating_add(5); GameEvent::Gold }
                    ItemKind::Meteor => { lives = lives.saturating_sub(1); GameEvent::Hit }
                };
                if events.len() < 8 {
                    events.push(ev);
                }
                return false;
            }
            it.y < 1.0 + ITEM_R
        });
        self.score = score;
        self.lives = lives;
        if self.lives == 0 {
            self.over = true;
            self.events.push(GameEvent::Over);
        }
    }

    /// Liefert den Zustand und leert die Ereignisliste.
    fn view(&mut self) -> GameView {
        GameView {
            basket_x: self.basket_x,
            basket_w: BASKET_W,
            basket_y: BASKET_Y,
            items: self.items.clone(),
            score: self.score,
            lives: self.lives,
            level: self.level() + 1,
            over: self.over,
            events: std::mem::take(&mut self.events),
        }
    }
}

#[derive(uniffi::Object)]
pub struct StarGame {
    seed: u64,
    state: Mutex<State>,
}

#[uniffi::export]
impl StarGame {
    #[uniffi::constructor]
    pub fn new(seed: u64) -> Self {
        Self { seed, state: Mutex::new(State::new(seed)) }
    }

    /// Ein Zeitschritt. `dir`: −1 links, 0 stehen, +1 rechts (andere Werte werden begrenzt).
    pub fn step(&self, dt_ms: u32, dir: i8) -> GameView {
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        s.step(dt_ms, dir);
        s.view()
    }

    pub fn restart(&self) -> GameView {
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let next_seed = s.rng ^ self.seed;
        *s = State::new(next_seed);
        s.view()
    }
}

pub const SOUND_RATE: u32 = 44_100;

/// Ein Ton: Frequenz (Hz), Beginn und Länge (ms), Lautstärke 0..1.
struct Note(f32, u32, u32, f32);

/// Selbst erzeugter Ton (16-bit PCM mono, 44,1 kHz) für ein Ereignis. Keine fremden
/// Sounddateien. Weiche „Glocken“-Klänge (Sinus + leiser Oberton, schneller Anschlag,
/// exponentielles Ausklingen) statt harter Piep-/Rechtecktöne; überlappende Töne werden
/// gemischt, Anfang und Ende sind still (kein Knacken).
pub fn game_sound(event: GameEvent) -> Vec<i16> {
    // Töne in Hz (C-Dur): C5 523, E5 659, G5 784, C6 1047, E6 1319, G6 1568.
    let notes: &[Note] = match event {
        GameEvent::Star => &[Note(1319.0, 0, 160, 0.8), Note(1568.0, 45, 200, 0.6)],
        GameEvent::Gold => &[Note(1047.0, 0, 180, 0.7), Note(1319.0, 70, 180, 0.7), Note(1568.0, 140, 180, 0.7), Note(2093.0, 210, 380, 0.6)],
        GameEvent::Hit => &[Note(196.0, 0, 260, 0.9), Note(147.0, 60, 320, 0.8)],
        GameEvent::Over => &[Note(784.0, 0, 260, 0.7), Note(659.0, 220, 260, 0.7), Note(523.0, 440, 260, 0.7), Note(392.0, 660, 600, 0.8)],
        GameEvent::Start => &[Note(523.0, 0, 200, 0.6), Note(659.0, 110, 200, 0.6), Note(784.0, 220, 200, 0.6), Note(1047.0, 330, 420, 0.7)],
    };
    let rate = SOUND_RATE as f32;
    let total_ms = notes.iter().map(|n| n.1 + n.2).max().unwrap_or(0) + 20;
    let mut mix = vec![0f32; (SOUND_RATE * total_ms / 1000) as usize];
    for &Note(f, start_ms, len_ms, vol) in notes {
        let start = (SOUND_RATE * start_ms / 1000) as usize;
        let n = (SOUND_RATE * len_ms / 1000) as usize;
        for i in 0..n {
            let t = i as f32 / rate;
            // 4 ms Anschlag, danach Ausklingen; die letzten 10 % weich auf 0.
            let attack = (t / 0.004).min(1.0);
            let decay = (-t * 6.0 / (len_ms as f32 / 1000.0)).exp();
            let tail = ((n - i) as f32 / (n as f32 * 0.1)).min(1.0);
            let w = (2.0 * std::f32::consts::PI * f * t).sin() + 0.25 * (4.0 * std::f32::consts::PI * f * t).sin();
            mix[start + i] += w * attack * decay * tail * vol;
        }
    }
    // Normalisieren auf 50 % Vollaussteuerung: laut genug, nie übersteuert.
    let peak = mix.iter().fold(0f32, |m, v| m.max(v.abs())).max(1e-6);
    let gain = 0.5 / peak;
    mix.iter().map(|v| (v * gain * i16::MAX as f32) as i16).collect()
}

/// Der Ton als WAV-Datei (RIFF, PCM 16-bit mono), z. B. für Androids SoundPool.
#[uniffi::export]
pub fn game_sound_wav(event: GameEvent) -> Vec<u8> {
    let pcm = game_sound(event);
    let data_len = (pcm.len() * 2) as u32;
    let mut out = Vec::with_capacity(44 + data_len as usize);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&SOUND_RATE.to_le_bytes());
    out.extend_from_slice(&(SOUND_RATE * 2).to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for v in pcm {
        out.extend_from_slice(&v.to_le_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn basket_stays_inside_and_huge_steps_are_capped() {
        let g = StarGame::new(42);
        let v = g.step(u32::MAX, i8::MIN);
        // u32::MAX ms zählt nur als 100 ms: Korb bewegt sich 0,13 statt bis zum Rand.
        assert!((v.basket_x - (0.5 - BASKET_SPEED * 0.1)).abs() < 1e-5, "{}", v.basket_x);
        assert!(v.items.iter().all(|i| i.y < 0.2), "Gegenstände springen nicht durchs Feld");
        let v = (0..50).fold(v, |_, _| g.step(100, -100));
        assert!((v.basket_x - BASKET_W / 2.0).abs() < 1e-6, "{}", v.basket_x);
        let v = (0..200).fold(v, |_, _| g.step(100, i8::MAX));
        assert!((v.basket_x - (1.0 - BASKET_W / 2.0)).abs() < 1e-6);
    }

    #[test]
    fn sounds_are_short_and_not_clipping() {
        for e in [GameEvent::Star, GameEvent::Gold, GameEvent::Hit, GameEvent::Over, GameEvent::Start] {
            let s = game_sound(e);
            assert!(!s.is_empty() && s.len() < 2 * SOUND_RATE as usize, "{e:?}: max 2 s");
            let peak = s.iter().map(|v| v.unsigned_abs()).max().unwrap();
            assert!(peak > i16::MAX as u16 / 3 && peak <= (i16::MAX / 2) as u16 + 1, "{e:?}: hörbar, nie übersteuert ({peak})");
            assert!(s[0].unsigned_abs() < 500 && s[s.len() - 1].unsigned_abs() < 200, "{e:?}: kein Knacken");
            // Kein Sprung zwischen zwei Abtastwerten (Knackser) – größer als ein Sinus bei 2,1 kHz erlaubt.
            assert!(s.windows(2).all(|w| (w[0] as i32 - w[1] as i32).abs() < 8_000), "{e:?}: stetig");
        }
    }

    #[test]
    fn wav_header_matches_data() {
        let w = game_sound_wav(GameEvent::Star);
        assert_eq!((&w[0..4], &w[8..16], &w[36..40]), (&b"RIFF"[..], &b"WAVEfmt "[..], &b"data"[..]));
        let data = u32::from_le_bytes(w[40..44].try_into().unwrap()) as usize;
        assert_eq!(w.len(), 44 + data);
        assert_eq!(u32::from_le_bytes(w[24..28].try_into().unwrap()), SOUND_RATE);
    }

    #[test]
    fn events_are_reported_once() {
        let g = StarGame::new(7);
        assert_eq!(g.step(0, 0).events, vec![GameEvent::Start]);
        assert!(g.step(0, 0).events.is_empty());
        let mut all = Vec::new();
        for _ in 0..200_000 {
            let v = g.step(16, 0);
            assert!(v.events.len() <= 9);
            all.extend(v.events);
            if v.over {
                break;
            }
        }
        assert_eq!(all.iter().filter(|e| **e == GameEvent::Hit).count(), START_LIVES as usize);
        assert_eq!(all.last(), Some(&GameEvent::Over));
        assert_eq!(g.restart().events, vec![GameEvent::Start]);
    }

    #[test]
    fn game_progresses_and_ends() {
        let g = StarGame::new(7);
        let mut v = g.step(0, 0);
        let mut steps = 0;
        // Korb steht still: früher oder später treffen ihn Meteore.
        while !v.over && steps < 200_000 {
            v = g.step(16, 0);
            assert!(v.items.len() <= MAX_ITEMS);
            assert!(v.items.iter().all(|i| i.x.is_finite() && i.y.is_finite()));
            steps += 1;
        }
        assert!(v.over && v.lives == 0, "Spiel endet");
        let frozen = g.step(16, 1);
        assert_eq!(frozen.basket_x, v.basket_x, "nach Spielende keine Bewegung");
        let r = g.restart();
        assert!(!r.over && r.lives == START_LIVES && r.score == 0 && r.items.is_empty());
    }

    #[test]
    fn following_items_scores_points() {
        let g = StarGame::new(1234);
        let mut v = g.step(0, 0);
        for _ in 0..20_000 {
            // einfacher „Spieler“: zum tiefsten Stern laufen, Meteoren ausweichen
            let target = v.items.iter().filter(|i| i.kind != ItemKind::Meteor).max_by(|a, b| a.y.total_cmp(&b.y));
            let dir = target.map(|t| if t.x > v.basket_x + 0.01 { 1 } else if t.x < v.basket_x - 0.01 { -1 } else { 0 }).unwrap_or(0);
            v = g.step(16, dir);
            if v.over {
                break;
            }
        }
        assert!(v.score > 20, "Punkte: {}", v.score);
        assert!(v.level >= 2);
    }
}
