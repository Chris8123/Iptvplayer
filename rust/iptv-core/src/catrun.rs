use crate::lang::t;
use std::sync::Mutex;

pub const WORLD_W: f32 = 160.0;
pub const CAT_X: f32 = 22.0;
pub const CAT_W: f32 = 12.0;
pub const CAT_H: f32 = 10.0;

const GRAVITY: f32 = 300.0;
const JUMP_V: f32 = 110.0;
const START_SPEED: f32 = 62.0;
const MAX_SPEED: f32 = 150.0;
const ACCEL: f32 = 1.6;
const STEP_MS: u32 = 8;
const MAX_FRAME_MS: u32 = 250;
const RESTART_DELAY_MS: u32 = 450;
const MAX_OBSTACLES: usize = 6;
const PEEK_MS: u32 = 3400;
const PEEK_FIRST_SCORE: u32 = 500;
const PEEK_EVERY: u32 = 700;
pub const PEEK_KINDS: u32 = 3;
const STRIDE_HZ_MIN: f32 = 2.6;
const STRIDE_HZ_MAX: f32 = 5.6;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CatPose {
    Idle,
    Run,
    Jump,
    Fall,
    Dead,
}

pub const SOUND_RATE: u32 = 22_050;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CatSound {
    Jump,
    Land,
    Hit,
}

#[uniffi::export]
pub fn cat_sound_rate() -> u32 {
    SOUND_RATE
}

#[uniffi::export]
pub fn cat_sound(kind: CatSound) -> Vec<i16> {
    let (ms, f0, f1, noise, level) = match kind {
        CatSound::Jump => (140u32, 380.0f32, 820.0f32, 0.0f32, 0.30f32),
        CatSound::Land => (70, 160.0, 90.0, 0.25, 0.22),
        CatSound::Hit => (380, 260.0, 70.0, 0.45, 0.34),
    };
    let n = (SOUND_RATE * ms / 1000) as usize;
    let mut phase = 0.0f32;
    let mut rng: u32 = 0x1234_5678;
    (0..n)
        .map(|i| {
            let t = i as f32 / n as f32;
            let f = f0 + (f1 - f0) * t;
            phase += 2.0 * std::f32::consts::PI * f / SOUND_RATE as f32;
            rng ^= rng << 13;
            rng ^= rng >> 17;
            rng ^= rng << 5;
            let white = (rng >> 8) as f32 / (1u32 << 24) as f32 * 2.0 - 1.0;
            let attack = (i as f32 / 60.0).min(1.0);
            let env = attack * (1.0 - t).powf(1.6);
            let tone = if matches!(kind, CatSound::Hit) {
                phase.sin().signum() * 0.6 + phase.sin() * 0.4
            } else {
                phase.sin()
            };
            let v = (tone * (1.0 - noise) + white * noise) * env * level;
            (v.clamp(-1.0, 1.0) * i16::MAX as f32) as i16
        })
        .collect()
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CatObstacle {
    pub x: f32,
    pub w: f32,
    pub h: f32,
    pub kind: u8,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CatView {
    pub y: f32,
    pub pose: CatPose,
    pub stride: f32,
    pub peek: f32,
    pub peek_progress: f32,
    pub peek_kind: u32,
    pub distance: f32,
    pub score: u32,
    pub best: u32,
    pub new_best: bool,
    pub obstacles: Vec<CatObstacle>,
    pub hint: String,
}

struct State {
    rng: u64,
    y: f32,
    vy: f32,
    speed: f32,
    distance: f32,
    stride: f32,
    peek_ms: u32,
    peek_count: u32,
    next_peek: u32,
    next_gap: f32,
    obstacles: Vec<CatObstacle>,
    started: bool,
    dead: bool,
    dead_ms: u32,
    carry_ms: u32,
    best: u32,
    new_best: bool,
}

#[derive(uniffi::Object)]
pub struct CatRun {
    state: Mutex<State>,
}

#[uniffi::export]
impl CatRun {
    #[uniffi::constructor]
    pub fn new(seed: u64) -> Self {
        let mut s = State {
            rng: seed | 1,
            y: 0.0,
            vy: 0.0,
            speed: START_SPEED,
            distance: 0.0,
            stride: 0.0,
            peek_ms: 0,
            peek_count: 0,
            next_peek: PEEK_FIRST_SCORE,
            next_gap: 0.0,
            obstacles: Vec::new(),
            started: false,
            dead: false,
            dead_ms: 0,
            carry_ms: 0,
            best: 0,
            new_best: false,
        };
        s.reset();
        CatRun { state: Mutex::new(s) }
    }

    pub fn jump(&self) -> CatView {
        let mut s = self.lock();
        if s.dead {
            if s.dead_ms >= RESTART_DELAY_MS {
                s.reset();
                s.started = true;
                s.vy = JUMP_V;
            }
        } else if !s.started {
            s.started = true;
            s.vy = JUMP_V;
        } else if s.y <= 0.0 {
            s.vy = JUMP_V;
        }
        s.view()
    }

    pub fn tick(&self, elapsed_ms: u32) -> CatView {
        let mut s = self.lock();
        let mut ms = s.carry_ms.saturating_add(elapsed_ms.min(MAX_FRAME_MS));
        while ms >= STEP_MS {
            ms -= STEP_MS;
            s.step(STEP_MS as f32 / 1000.0);
        }
        s.carry_ms = ms;
        s.view()
    }

    pub fn view(&self) -> CatView {
        self.lock().view()
    }
}

impl CatRun {
    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

impl State {
    fn next_rand(&mut self) -> u64 {
        let mut x = self.rng;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.rng = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }

    fn unit(&mut self) -> f32 {
        (self.next_rand() >> 40) as f32 / (1u64 << 24) as f32
    }

    fn reset(&mut self) {
        self.y = 0.0;
        self.vy = 0.0;
        self.speed = START_SPEED;
        self.distance = 0.0;
        self.stride = 0.0;
        self.peek_ms = 0;
        self.peek_count = 0;
        self.next_peek = PEEK_FIRST_SCORE;
        self.obstacles.clear();
        self.started = false;
        self.dead = false;
        self.dead_ms = 0;
        self.carry_ms = 0;
        self.new_best = false;
        self.next_gap = WORLD_W * 0.9;
    }

    fn score(&self) -> u32 {
        (self.distance / 4.0) as u32
    }

    fn step(&mut self, dt: f32) {
        if self.dead {
            self.dead_ms = self.dead_ms.saturating_add(STEP_MS);
            return;
        }
        if !self.started {
            return;
        }
        self.vy -= GRAVITY * dt;
        self.y += self.vy * dt;
        if self.y <= 0.0 {
            self.y = 0.0;
            self.vy = 0.0;
        }
        self.speed = (self.speed + ACCEL * dt).min(MAX_SPEED);
        let dx = self.speed * dt;
        self.distance += dx;
        let hz = STRIDE_HZ_MIN + (STRIDE_HZ_MAX - STRIDE_HZ_MIN) * ((self.speed - START_SPEED) / (MAX_SPEED - START_SPEED)).clamp(0.0, 1.0);
        if self.y <= 0.0 {
            self.stride += hz * dt;
        }
        if self.peek_ms > 0 {
            self.peek_ms = (self.peek_ms + STEP_MS).min(PEEK_MS + 1);
            if self.peek_ms > PEEK_MS {
                self.peek_ms = 0;
            }
        } else if self.score() >= self.next_peek {
            self.peek_ms = 1;
            self.peek_count = self.peek_count.saturating_add(1);
            self.next_peek = self.next_peek.saturating_add(PEEK_EVERY);
        }
        for o in &mut self.obstacles {
            o.x -= dx;
        }
        self.obstacles.retain(|o| o.x + o.w > -4.0);
        self.next_gap -= dx;
        if self.next_gap <= 0.0 && self.obstacles.len() < MAX_OBSTACLES {
            self.spawn();
        }
        if self.hits() {
            self.dead = true;
            self.dead_ms = 0;
            self.vy = 0.0;
            let score = self.score();
            if score > self.best {
                self.best = score;
                self.new_best = true;
            }
        }
    }

    fn spawn(&mut self) {
        let kind = (self.next_rand() % 3) as u8;
        let (w, h) = match kind {
            0 => (8.0 + self.unit() * 4.0, 8.0 + self.unit() * 4.0),
            1 => (6.0 + self.unit() * 3.0, 10.0 + self.unit() * 5.0),
            _ => (12.0 + self.unit() * 6.0, 7.0 + self.unit() * 3.0),
        };
        self.obstacles.push(CatObstacle { x: WORLD_W + 4.0, w, h, kind });
        let air_time = 2.0 * JUMP_V / GRAVITY;
        let reach = self.speed * air_time;
        let spread = self.unit();
        self.next_gap = reach * (0.75 + spread * 1.1) + w + CAT_W;
    }

    fn hits(&self) -> bool {
        let left = CAT_X + 2.0;
        let right = CAT_X + CAT_W - 2.0;
        let bottom = self.y;
        self.obstacles.iter().any(|o| {
            let o_left = o.x + 1.0;
            let o_right = o.x + o.w - 1.0;
            let o_top = o.h - 1.0;
            right > o_left && left < o_right && bottom < o_top
        })
    }

    fn peek_amount(&self) -> f32 {
        if self.peek_ms == 0 {
            return 0.0;
        }
        let t = self.peek_ms as f32 / PEEK_MS as f32;
        let k = if t < 0.2 {
            t / 0.2
        } else if t > 0.8 {
            (1.0 - t) / 0.2
        } else {
            1.0
        };
        let k = k.clamp(0.0, 1.0);
        k * k * (3.0 - 2.0 * k)
    }

    fn view(&self) -> CatView {
        let pose = if self.dead {
            CatPose::Dead
        } else if !self.started {
            CatPose::Idle
        } else if self.vy > 0.0 {
            CatPose::Jump
        } else if self.y > 0.0 {
            CatPose::Fall
        } else {
            CatPose::Run
        };
        let hint = if self.dead {
            t("Game over – OK = nochmal", "Game over – OK = try again")
        } else if !self.started {
            t("OK oder Tippen = springen", "OK or tap = jump")
        } else {
            String::new()
        };
        CatView {
            y: self.y,
            pose,
            stride: self.stride,
            peek: self.peek_amount(),
            peek_progress: self.peek_ms as f32 / PEEK_MS as f32,
            peek_kind: self.peek_count.saturating_sub(1) % PEEK_KINDS,
            distance: self.distance,
            score: self.score(),
            best: self.best.max(if self.dead { 0 } else { self.score() }),
            new_best: self.new_best,
            obstacles: self.obstacles.clone(),
            hint,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run_ms(game: &CatRun, ms: u32) -> CatView {
        let mut v = game.view();
        for _ in 0..ms / 16 {
            v = game.tick(16);
        }
        v
    }

    #[test]
    fn waits_for_the_first_jump() {
        let game = CatRun::new(1);
        let v = run_ms(&game, 2000);
        assert_eq!(v.pose, CatPose::Idle);
        assert_eq!(v.distance, 0.0);
        assert_eq!(game.jump().pose, CatPose::Jump);
    }

    #[test]
    fn jump_has_a_sane_arc() {
        let game = CatRun::new(2);
        game.jump();
        let mut peak = 0.0f32;
        let mut ms = 0;
        while game.view().y > 0.0 || ms == 0 {
            let v = game.tick(8);
            peak = peak.max(v.y);
            ms += 8;
            if v.pose == CatPose::Dead {
                break;
            }
            assert!(ms < 2000);
        }
        assert!(peak > 16.0 && peak < 24.0, "{peak}");
        assert!((600..900).contains(&ms), "{ms}");
    }

    #[test]
    fn no_double_jump_in_the_air() {
        let game = CatRun::new(3);
        game.jump();
        run_ms(&game, 200);
        let before = game.view().y;
        game.jump();
        let after = game.tick(8).y;
        assert!(after < before + 2.0);
    }

    #[test]
    fn standing_still_eventually_dies_and_restarts() {
        let game = CatRun::new(4);
        game.jump();
        let mut v = game.view();
        while v.pose != CatPose::Dead {
            v = game.tick(16);
        }
        assert_eq!(game.jump().pose, CatPose::Dead, "kurze Sperre nach dem Tod");
        run_ms(&game, 600);
        let again = game.jump();
        assert_ne!(again.pose, CatPose::Dead);
        assert_eq!(again.score, 0);
        assert_eq!(again.best.max(1), again.best);
    }

    #[test]
    fn a_timed_jumper_can_survive() {
        let game = CatRun::new(5);
        game.jump();
        let mut survived_ms = 0u32;
        for _ in 0..(40_000 / 8) {
            let v = game.view();
            let speed = (START_SPEED + ACCEL * survived_ms as f32 / 1000.0).min(MAX_SPEED);
            let threat = v.obstacles.iter().any(|o| {
                let d = o.x - (CAT_X + CAT_W);
                d > 0.0 && d < speed * 0.22
            });
            if threat && v.y == 0.0 {
                game.jump();
            }
            let v = game.tick(8);
            if v.pose == CatPose::Dead {
                break;
            }
            survived_ms += 8;
        }
        assert!(survived_ms > 39_000, "{survived_ms}");
    }

    #[test]
    fn obstacles_stay_bounded_and_game_is_deterministic() {
        let a = CatRun::new(9);
        let b = CatRun::new(9);
        a.jump();
        b.jump();
        for _ in 0..500 {
            let va = a.tick(16);
            let vb = b.tick(16);
            assert_eq!(va, vb);
            assert!(va.obstacles.len() <= MAX_OBSTACLES);
        }
    }

    #[test]
    fn hostile_timing_is_harmless() {
        let game = CatRun::new(0);
        game.jump();
        for ms in [0, 1, u32::MAX, 7, u32::MAX, 250] {
            let v = game.tick(ms);
            assert!(v.y.is_finite() && v.y >= 0.0 && v.y < 40.0);
            assert!(v.distance.is_finite());
        }
        for _ in 0..2000 {
            game.jump();
            game.tick(250);
        }
    }

    #[test]
    fn sounds_are_short_audible_and_bounded() {
        for kind in [CatSound::Jump, CatSound::Land, CatSound::Hit] {
            let a = cat_sound(kind);
            assert_eq!(a, cat_sound(kind));
            let ms = a.len() as u32 * 1000 / cat_sound_rate();
            assert!((60..=400).contains(&ms), "{ms}");
            let peak = a.iter().map(|v| (*v as i32).abs()).max().unwrap();
            assert!(peak > 3000 && peak < 16000, "{peak}");
            assert_eq!(*a.last().unwrap(), 0);
        }
    }

    #[test]
    fn visitor_peeks_once_around_500_points() {
        let game = CatRun::new(21);
        game.jump();
        let mut seen = 0;
        let mut was = false;
        let mut max_amount = 0.0f32;
        let mut kinds = std::collections::BTreeSet::new();
        for _ in 0..(120_000 / 8) {
            let v = game.view();
            let speed_ok = v.obstacles.iter().any(|o| {
                let d = o.x - (CAT_X + CAT_W);
                d > 0.0 && d < 16.0
            });
            if speed_ok && v.y == 0.0 {
                game.jump();
            }
            let v = game.tick(8);
            if v.pose == CatPose::Dead {
                break;
            }
            if v.peek > 0.0 && !was {
                seen += 1;
                assert!(v.score >= 500);
            }
            was = v.peek > 0.0;
            assert!(v.peek_kind < PEEK_KINDS);
            if v.peek > 0.0 {
                kinds.insert(v.peek_kind);
            }
            assert!((0.0..=1.0).contains(&v.peek) && (0.0..=1.0).contains(&v.peek_progress));
            max_amount = max_amount.max(v.peek);
        }
        assert!(seen >= 1, "{seen}");
        assert!(max_amount > 0.99);
        assert_eq!(kinds.iter().next(), Some(&0));
    }

    #[test]
    fn best_score_is_kept_across_restarts() {
        let game = CatRun::new(11);
        game.jump();
        run_ms(&game, 6000);
        let died = game.view();
        assert_eq!(died.pose, CatPose::Dead);
        let best = died.best;
        run_ms(&game, 600);
        game.jump();
        assert!(game.view().best >= best);
    }
}
