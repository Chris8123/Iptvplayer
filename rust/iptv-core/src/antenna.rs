//! Easter Egg „Antenne ausrichten“ (7× OK auf „Über IPTV Player“).
//!
//! Irgendwo auf dem Kreis versteckt sich ein Sender. Mit ◀ ▶ wird die Antenne
//! gedreht; je näher sie am Sender steht, desto weniger Bildrauschen. Hält man das
//! Signal eine Sekunde lang fast perfekt, ist der Sender gefunden. Jede Runde wird
//! der Empfangsbereich schmaler. Ohne Ton, ohne Netz, ohne gespeicherte Daten.

use std::sync::Mutex;

/// Millisekunden, die das Signal über [`LOCK_LEVEL`] bleiben muss.
const LOCK_MS: u32 = 1000;
/// Ab hier gilt der Empfang als „perfekt“.
pub const LOCK_LEVEL: f32 = 0.9;
/// Halbe Breite des Empfangsbereichs in Grad (Runde 1), schrumpft je Runde.
const START_WIDTH: f32 = 70.0;
const MIN_WIDTH: f32 = 20.0;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AntennaView {
    /// Antennenrichtung in Grad (0 bis unter 360).
    pub angle: f32,
    /// Empfang 0 (nur Rauschen) bis 1 (klares Bild).
    pub signal: f32,
    /// Fortschritt beim Halten des Signals, 0 bis 1.
    pub lock: f32,
    /// Sender in dieser Runde gefunden (OK = nächste Runde).
    pub found: bool,
    /// Runde, ab 1.
    pub round: u32,
    pub hint: String,
}

struct State {
    rng: u64,
    target: f32,
    angle: f32,
    width: f32,
    held_ms: u32,
    found: bool,
    round: u32,
}

#[derive(uniffi::Object)]
pub struct AntennaHunt {
    state: Mutex<State>,
}

#[uniffi::export]
impl AntennaHunt {
    #[uniffi::constructor]
    pub fn new(seed: u64) -> Self {
        let mut s = State { rng: seed | 1, target: 0.0, angle: 0.0, width: START_WIDTH, held_ms: 0, found: false, round: 1 };
        s.place_target();
        AntennaHunt { state: Mutex::new(s) }
    }

    /// Antenne um `delta` Grad drehen (negativ = links). Pro Aufruf höchstens 45°.
    pub fn turn(&self, delta: f32) -> AntennaView {
        let mut s = self.lock();
        if !s.found && delta.is_finite() {
            s.angle = (s.angle + delta.clamp(-45.0, 45.0)).rem_euclid(360.0);
            if s.signal() < LOCK_LEVEL {
                s.held_ms = 0;
            }
        }
        s.view()
    }

    /// Zeit vergeht (Bildwechsel): Signal halten zählt nur, solange es stark genug ist.
    pub fn tick(&self, elapsed_ms: u32) -> AntennaView {
        let mut s = self.lock();
        if !s.found {
            if s.signal() >= LOCK_LEVEL {
                s.held_ms = s.held_ms.saturating_add(elapsed_ms.min(250));
                if s.held_ms >= LOCK_MS {
                    s.found = true;
                }
            } else {
                s.held_ms = 0;
            }
        }
        s.view()
    }

    /// Nach einem Fund: nächste Runde mit schmalerem Empfangsbereich.
    pub fn next_round(&self) -> AntennaView {
        let mut s = self.lock();
        if s.found {
            s.round = s.round.saturating_add(1);
            s.width = (s.width * 0.8).max(MIN_WIDTH);
            s.found = false;
            s.held_ms = 0;
            s.place_target();
        }
        s.view()
    }

    pub fn view(&self) -> AntennaView {
        self.lock().view()
    }
}

impl AntennaHunt {
    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

impl State {
    fn next_rand(&mut self) -> u64 {
        // xorshift64*: reicht für ein Spiel, keine Kryptografie.
        let mut x = self.rng;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.rng = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }

    /// Sender mindestens 90° von der aktuellen Richtung entfernt verstecken.
    fn place_target(&mut self) {
        let offset = 90.0 + (self.next_rand() % 181) as f32;
        let side = if self.next_rand().is_multiple_of(2) { 1.0 } else { -1.0 };
        self.target = (self.angle + side * offset).rem_euclid(360.0);
    }

    fn signal(&self) -> f32 {
        let d = (self.angle - self.target).rem_euclid(360.0);
        let d = d.min(360.0 - d);
        // Linear: Bei der kleinsten Breite bleiben ±2° für „perfekt“ (mit 1°-Schritten erreichbar).
        (1.0 - d / self.width).max(0.0)
    }

    fn view(&self) -> AntennaView {
        let signal = if self.found { 1.0 } else { self.signal() };
        let hint = match signal {
            _ if self.found => "Empfang perfekt! OK = nächster Sender",
            s if s >= LOCK_LEVEL => "Fast … ruhig halten",
            s if s >= 0.5 => "Gutes Signal, nur noch ein Stück",
            s if s > 0.0 => "Da ist etwas …",
            _ => "Kein Signal – Antenne drehen",
        };
        AntennaView {
            angle: self.angle,
            signal,
            lock: (self.held_ms as f32 / LOCK_MS as f32).min(1.0),
            found: self.found,
            round: self.round,
            hint: hint.to_string(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn find(game: &AntennaHunt) -> u32 {
        // Im Kreis drehen, bis das Signal stark genug ist, dann halten.
        let mut steps = 0;
        while game.view().signal < LOCK_LEVEL {
            game.turn(1.0);
            steps += 1;
            assert!(steps <= 360, "einmal herum muss reichen");
        }
        for _ in 0..4 {
            game.tick(250);
        }
        steps
    }

    #[test]
    fn target_is_found_by_turning_and_holding() {
        let game = AntennaHunt::new(42);
        let start = game.view();
        assert_eq!(start.signal, 0.0, "Start weit weg vom Sender");
        assert!(!start.found);
        assert!(find(&game) > 0);
        let v = game.view();
        assert!(v.found && v.lock >= 1.0 && v.signal == 1.0);
        // Gefunden: Drehen ändert nichts mehr, bis OK.
        assert_eq!(game.turn(30.0).angle, v.angle);
        let next = game.next_round();
        assert_eq!(next.round, 2);
        assert!(!next.found && next.signal < LOCK_LEVEL);
    }

    #[test]
    fn leaving_the_signal_resets_the_lock() {
        let game = AntennaHunt::new(7);
        find(&game);
        let game = AntennaHunt::new(7);
        while game.view().signal < LOCK_LEVEL {
            game.turn(1.0);
        }
        game.tick(250);
        assert!(game.view().lock > 0.0);
        game.turn(45.0);
        game.turn(45.0);
        assert_eq!(game.tick(250).lock, 0.0);
        assert!(!game.view().found);
    }

    #[test]
    fn hostile_inputs_are_harmless() {
        let game = AntennaHunt::new(0);
        for d in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 1e30, -1e30] {
            let v = game.turn(d);
            assert!(v.angle.is_finite() && (0.0..360.0).contains(&v.angle), "{d}: {}", v.angle);
        }
        // Riesige Zeitsprünge zählen höchstens 250 ms je Bild.
        let v = game.tick(u32::MAX);
        assert!(v.lock <= 0.25);
        // Viele Runden: Breite bleibt begrenzt, Runde läuft nicht über.
        for _ in 0..200 {
            find(&game);
            game.next_round();
        }
        assert_eq!(game.view().round, 201);
    }
}
