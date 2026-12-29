//! Bounded ring buffer holding early `ReadSelf`/`PlayedSelf` receipts and
//! reactions that arrive before their target message is archived.

use std::collections::VecDeque;
use std::time::{Duration, Instant};

/// Maximum age an early event may wait for its target message (1 hour).
pub const MAX_AGE: Duration = Duration::from_secs(60 * 60);

/// Maximum number of queued entries per event kind (oldest evicted first).
pub const MAX_WAITING: usize = 512;

#[derive(Debug, Clone)]
struct WaitingRead {
    chat: String,
    id: String,
    played: bool,
    queued: Instant,
}

/// Reaction or removal waiting for its target message to be archived.
#[derive(Debug, Clone)]
pub struct WaitingReaction {
    pub chat: String,
    pub target: String,
    pub sender: String,
    pub from_me: bool,
    pub emoji: String,
    pub sent_at: i64,
    queued: Instant,
}

impl WaitingReaction {
    pub fn new(
        chat: impl Into<String>,
        target: impl Into<String>,
        sender: impl Into<String>,
        from_me: bool,
        emoji: impl Into<String>,
        sent_at: i64,
    ) -> Self {
        Self {
            chat: chat.into(),
            target: target.into(),
            sender: sender.into(),
            from_me,
            emoji: emoji.into(),
            sent_at,
            queued: Instant::now(),
        }
    }
}

/// In-memory FIFO buffer for early receipts and reactions.
#[derive(Debug, Default)]
pub struct EarlyEvents {
    reads: VecDeque<WaitingRead>,
    reactions: VecDeque<WaitingReaction>,
}

impl EarlyEvents {
    pub fn new() -> Self {
        Self::default()
    }

    /// Records an early self-read or self-play receipt for a message not yet archived.
    pub fn wait_read(&mut self, chat: &str, id: &str, played: bool) {
        let now = Instant::now();
        self.prune(now);
        if let Some(existing) = self
            .reads
            .iter_mut()
            .find(|r| r.chat == chat && r.id == id)
        {
            existing.played |= played;
            return;
        }
        if self.reads.len() >= MAX_WAITING {
            self.reads.pop_front();
        }
        self.reads.push_back(WaitingRead {
            chat: chat.to_owned(),
            id: id.to_owned(),
            played,
            queued: now,
        });
    }

    /// Records an early reaction (or removal when `emoji` is empty). Newer timestamp per sender wins.
    pub fn wait_reaction(&mut self, reaction: WaitingReaction) {
        let now = Instant::now();
        self.prune(now);
        if let Some(existing) = self.reactions.iter_mut().find(|r| {
            r.chat == reaction.chat
                && r.target == reaction.target
                && r.sender == reaction.sender
        }) {
            if existing.sent_at <= reaction.sent_at {
                *existing = reaction;
            }
            return;
        }
        if self.reactions.len() >= MAX_WAITING {
            self.reactions.pop_front();
        }
        self.reactions.push_back(reaction);
    }

    /// Takes any early read/play receipt waiting for `(chat, id)`.
    /// Returns `Some(played)` when a receipt was waiting.
    pub fn take_read(&mut self, chat: &str, id: &str) -> Option<bool> {
        let mut found = None;
        self.reads.retain(|r| {
            if r.chat == chat && r.id == id {
                found = Some(found.unwrap_or(false) || r.played);
                false
            } else {
                true
            }
        });
        found
    }

    /// Takes all early reactions waiting for `(chat, id)`, sorted oldest-first.
    pub fn take_reactions(&mut self, chat: &str, id: &str) -> Vec<WaitingReaction> {
        let mut taken = Vec::new();
        let mut kept = VecDeque::with_capacity(self.reactions.len());
        for reaction in self.reactions.drain(..) {
            if reaction.chat == chat && reaction.target == id {
                taken.push(reaction);
            } else {
                kept.push_back(reaction);
            }
        }
        self.reactions = kept;
        taken.sort_by_key(|r| r.sent_at);
        taken
    }

    /// Re-keys entries filed under an `@lid` JID to its canonical `@s.whatsapp.net` JID.
    pub fn rekey(&mut self, from: &str, to: &str) -> Vec<String> {
        if from == to {
            return Vec::new();
        }
        for r in &mut self.reads {
            if r.chat == from {
                r.chat = to.to_owned();
            }
        }
        for r in &mut self.reactions {
            if r.chat == from {
                r.chat = to.to_owned();
            }
            if r.sender == from {
                r.sender = to.to_owned();
            }
        }
        let mut ids: Vec<String> = self
            .reads
            .iter()
            .filter(|r| r.chat == to)
            .map(|r| r.id.clone())
            .chain(
                self.reactions
                    .iter()
                    .filter(|r| r.chat == to)
                    .map(|r| r.target.clone()),
            )
            .collect();
        ids.sort();
        ids.dedup();
        ids
    }

    /// Drops entries older than [`MAX_AGE`].
    pub fn prune(&mut self, now: Instant) {
        let fresh = |queued: Instant| now.saturating_duration_since(queued) < MAX_AGE;
        self.reads.retain(|r| fresh(r.queued));
        self.reactions.retain(|r| fresh(r.queued));
    }

    pub fn clear(&mut self) {
        self.reads.clear();
        self.reactions.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn early_read_merges_played_and_rekeys() {
        let mut early = EarlyEvents::new();
        early.wait_read("100@lid", "m1", false);
        early.wait_read("200@s.whatsapp.net", "m1", true);
        let ids = early.rekey("100@lid", "200@s.whatsapp.net");
        assert_eq!(ids, vec!["m1".to_owned()]);
        assert_eq!(early.take_read("200@s.whatsapp.net", "m1"), Some(true));
        assert_eq!(early.take_read("200@s.whatsapp.net", "m1"), None);
    }

    #[test]
    fn early_reactions_keep_newest_per_sender() {
        let mut early = EarlyEvents::new();
        early.wait_reaction(WaitingReaction::new("c", "m", "a", false, "👍", 200));
        early.wait_reaction(WaitingReaction::new("c", "m", "a", false, "❤️", 100));
        let taken = early.take_reactions("c", "m");
        assert_eq!(taken.len(), 1);
        assert_eq!(taken[0].emoji, "👍");
    }
}
