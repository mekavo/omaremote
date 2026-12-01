use std::collections::{HashMap, HashSet};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const BACKGROUND_GRACE: Duration = Duration::from_secs(60);

const TICKET_TTL: Duration = Duration::from_secs(120);
const TICKET_LIMIT: usize = 64;
const ENDED_LEASE_LIMIT: usize = 1024;

enum TicketPhase {
    Prepared,
    Cancelled,
    CancellationPending,
    Starting { cancelled: bool },
    Finished(Option<serde_json::Value>),
}

struct StartupTicket {
    owner: String,
    expires: Instant,
    phase: TicketPhase,
    worker_reaped: Option<Arc<AtomicBool>>,
}

impl StartupTicket {
    fn worker_reaped(&self) -> bool {
        self.worker_reaped
            .as_ref()
            .is_none_or(|reaped| reaped.load(Ordering::Acquire))
    }

    fn confirm_cancel(&mut self, now: Instant) {
        self.phase = TicketPhase::Cancelled;
        self.expires = now + TICKET_TTL;
    }
}

pub enum Startup {
    Begin,
    Replay(serde_json::Value),
    Reject,
}

pub struct Session {
    tickets: HashMap<String, StartupTicket>,
    generation: u64,
    last_heartbeat: Option<Instant>,
    background_deadline: Option<Instant>,
    visibility_sequence: u64,
    owner: String,
    lease_id: String,
    interrupted_lease: Option<(String, String)>,
    locally_ended_leases: HashSet<String>,
    ended_lease_history_full: bool,
    lock_pending: bool,
    lock_security_confirmed: bool,
    lock_retry_at: Option<Instant>,
    lock_retry_delay: Duration,
    lock_on_disconnect: bool,
    mouse_buttons: u8,
    unlock_deadline: Option<Instant>,
    pub media_bind: Option<std::net::SocketAddr>,
    pub media: Option<crate::media::Media>,
    pub cursor_tracker: Option<crate::cursor::Tracker>,
    pub private_control: Option<crate::private_control::Control>,
    pub display_resource: Option<String>,
    pub display_output: Option<crate::display::Output>,
    pub layout_changed: Option<Instant>,
    /// A display worker reservation. External compositor work must not hold
    /// the session mutex; this fence makes its eventual commit conditional.
    pub display_operation: Option<(u64, String, String)>,
    /// Resource/intention retained while the worker is in flight, including
    /// after close() fences the old generation. It is cleared only when that
    /// worker has exited and explicitly releases its reservation.
    pub display_operation_resource: Option<String>,
    pub diagnostic_stage: String,
    pub diagnostic_reason: String,
    pub diagnostic_updated_at: u64,
}

impl Default for Session {
    fn default() -> Self {
        Self {
            tickets: HashMap::new(),
            generation: 0,
            last_heartbeat: None,
            background_deadline: None,
            visibility_sequence: 0,
            owner: String::new(),
            lease_id: String::new(),
            interrupted_lease: None,
            locally_ended_leases: HashSet::new(),
            ended_lease_history_full: false,
            lock_pending: false,
            lock_security_confirmed: false,
            lock_retry_at: None,
            lock_retry_delay: Duration::ZERO,
            lock_on_disconnect: true,
            mouse_buttons: 0,
            unlock_deadline: None,
            media_bind: None,
            media: None,
            cursor_tracker: None,
            private_control: None,
            display_resource: None,
            display_output: None,
            layout_changed: None,
            display_operation: None,
            display_operation_resource: None,
            diagnostic_stage: "idle".into(),
            diagnostic_reason: "ready".into(),
            diagnostic_updated_at: 0,
        }
    }
}

impl Session {
    pub fn prepare_ticket(&mut self, now: Instant, owner: &str, id: &str) -> bool {
        let recovery_complete = !self.needs_lock() && self.display_operation.is_none();
        let active_lease = self.last_heartbeat.map(|_| self.lease_id.as_str());
        self.tickets.retain(|id, ticket| {
            if matches!(ticket.phase, TicketPhase::CancellationPending) {
                if recovery_complete && ticket.worker_reaped() {
                    ticket.confirm_cancel(now);
                }
                return true;
            }
            now < ticket.expires
                || matches!(ticket.phase, TicketPhase::Starting { .. })
                || (matches!(ticket.phase, TicketPhase::Finished(_))
                    && active_lease == Some(id.as_str())
                    && ticket.owner == self.owner)
        });
        if self.tickets.len() >= TICKET_LIMIT || self.tickets.contains_key(id) {
            return false;
        }
        self.tickets.insert(
            id.into(),
            StartupTicket {
                owner: owner.into(),
                expires: now + TICKET_TTL,
                phase: TicketPhase::Prepared,
                worker_reaped: None,
            },
        );
        true
    }

    pub fn start_ticket(&mut self, now: Instant, owner: &str, id: &str) -> Startup {
        self.expire_background(now);
        let current = self.owned_by(owner, id);
        let Some(ticket) = self.tickets.get_mut(id) else {
            return Startup::Reject;
        };
        if ticket.owner != owner || now >= ticket.expires {
            return Startup::Reject;
        }
        match &ticket.phase {
            TicketPhase::Prepared => {
                ticket.phase = TicketPhase::Starting { cancelled: false };
                Startup::Begin
            }
            TicketPhase::Finished(Some(reply)) if current => Startup::Replay(reply.clone()),
            _ => Startup::Reject,
        }
    }

    pub fn ticket_allows_start(&self, owner: &str, id: &str) -> bool {
        self.tickets.get(id).is_some_and(|ticket| {
            ticket.owner == owner
                && matches!(ticket.phase, TicketPhase::Starting { cancelled: false })
        })
    }

    pub fn watch_ticket_worker(&mut self, id: &str, reaped: Arc<AtomicBool>) {
        if let Some(ticket) = self.tickets.get_mut(id) {
            ticket.worker_reaped = Some(reaped);
        }
    }

    /// Record that the HTTP startup worker returned. Media process teardown
    /// can continue asynchronously after this point.
    pub fn finish_ticket(&mut self, id: &str, reply: Option<serde_json::Value>) -> bool {
        let Some(ticket) = self.tickets.get_mut(id) else {
            return false;
        };
        let accepted = matches!(ticket.phase, TicketPhase::Starting { cancelled: false });
        ticket.phase = if accepted {
            TicketPhase::Finished(reply)
        } else {
            TicketPhase::CancellationPending
        };
        accepted
    }

    /// A foreign or unknown ticket cannot confirm cleanup. A known ticket
    /// fences future admission immediately, even while cleanup is pending.
    pub fn cancel_ticket(&mut self, now: Instant, owner: &str, id: &str) -> Option<bool> {
        let ticket = self
            .tickets
            .get_mut(id)
            .filter(|ticket| ticket.owner == owner)?;
        let running = match ticket.phase {
            TicketPhase::Prepared => {
                ticket.confirm_cancel(now);
                return Some(true);
            }
            TicketPhase::Cancelled => return Some(true),
            TicketPhase::Starting { .. } => {
                ticket.phase = TicketPhase::Starting { cancelled: true };
                true
            }
            TicketPhase::Finished(_) | TicketPhase::CancellationPending => {
                ticket.phase = TicketPhase::CancellationPending;
                false
            }
        };
        let worker_reaped = ticket.worker_reaped.clone();
        if self.owned_by(owner, id) {
            self.end_current_lease();
        }
        let complete = !running
            && worker_reaped.is_none_or(|reaped| reaped.load(Ordering::Acquire))
            && !self.needs_lock()
            && self.display_operation.is_none();
        if complete {
            self.tickets
                .get_mut(id)
                .expect("ticket remains in the table")
                .confirm_cancel(now);
        }
        Some(complete)
    }

    /// Public local presentation state, never a bearer credential or lease.
    pub fn generation(&self) -> u64 {
        self.generation
    }
    pub fn diagnostic(&self) -> (&str, &str, u64) {
        (
            &self.diagnostic_stage,
            &self.diagnostic_reason,
            self.diagnostic_updated_at,
        )
    }
    pub fn record_diagnostic(&mut self, stage: &str, reason: &str) {
        self.diagnostic_stage = stage.to_owned();
        self.diagnostic_reason = reason.to_owned();
        self.diagnostic_updated_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |value| value.as_secs());
    }
    pub fn clear_diagnostic(&mut self) {
        self.record_diagnostic("idle", "ready");
    }
    pub fn controller(&self) -> Option<&str> {
        (self.last_heartbeat.is_some() && !self.owner.is_empty() && !self.lease_id.is_empty())
            .then_some(self.owner.as_str())
    }
    pub fn take_back_control(&mut self, generation: u64) -> std::io::Result<()> {
        if generation == 0 || generation != self.generation || self.controller().is_none() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "remote session changed",
            ));
        }
        // Fence every old input lease immediately. The normal watchdog retains
        // responsibility for display recovery and the negotiated exit lock.
        self.end_current_lease();
        Ok(())
    }
    fn end_current_lease(&mut self) {
        if self.locally_ended_leases.len() < ENDED_LEASE_LIMIT {
            self.locally_ended_leases.insert(self.lease_id.clone());
        } else {
            // Keep bounded history without letting an evicted lease resume.
            self.ended_lease_history_full = true;
        }
        self.close();
    }
    pub fn can_start(&self, owner: &str) -> bool {
        self.background_deadline.is_none()
            && self.display_operation.is_none()
            && (self.display_resource.is_none() || self.owner == owner)
    }
    pub fn layout_rate_limited(
        &self,
        requested: Option<crate::display::Layout>,
        now: Instant,
    ) -> bool {
        requested.is_some_and(|r| self.display_output.as_ref().is_some_and(|o| o.layout != r))
            && self
                .layout_changed
                .is_some_and(|t| now.saturating_duration_since(t) < Duration::from_millis(300))
    }
    pub fn mouse_buttons(&self) -> u8 {
        self.mouse_buttons
    }
    pub fn set_mouse_buttons(&mut self, buttons: u8) {
        self.mouse_buttons = buttons;
    }
    #[cfg(test)]
    pub fn start(&mut self, now: Instant, owner: &str, lease_id: &str) -> std::io::Result<u64> {
        self.start_with_policy(now, owner, lease_id, true)
    }
    #[cfg(test)]
    pub fn start_with_policy(
        &mut self,
        now: Instant,
        owner: &str,
        lease_id: &str,
        lock_on_disconnect: bool,
    ) -> std::io::Result<u64> {
        if !self.can_start(owner) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "managed desktop has another controller",
            ));
        }
        self.interrupted_lease = None;
        self.media.take();
        self.cursor_tracker.take();
        self.private_control.take();
        self.unlock_deadline = None;
        self.clear_visibility();
        self.generation = self.generation.wrapping_add(1);
        self.last_heartbeat = Some(now);
        self.owner = owner.to_owned();
        self.lease_id = lease_id.to_owned();
        self.lock_on_disconnect = lock_on_disconnect;
        Ok(self.generation)
    }
    pub fn heartbeat(&mut self, now: Instant, owner: &str, lease_id: &str) -> bool {
        self.expire_background(now);
        if !self.owned_by(owner, lease_id) {
            return false;
        }
        if self
            .private_control
            .as_mut()
            .is_some_and(|control| control.heartbeat().is_err())
        {
            self.close();
            return false;
        }
        self.last_heartbeat = Some(now);
        true
    }
    pub fn rotate_private(
        &mut self,
        now: Instant,
        owner: &str,
        previous: &str,
        lease: &str,
    ) -> std::io::Result<u64> {
        self.expire_background(now);
        if self.background_deadline.is_some()
            || self.private_control.is_none()
            || self.needs_lock()
            || !self.owned_by(owner, previous)
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "private controller changed",
            ));
        }
        self.media.take();
        self.cursor_tracker.take();
        self.interrupted_lease = None;
        self.unlock_deadline = None;
        self.clear_visibility();
        self.generation = self.generation.wrapping_add(1);
        self.last_heartbeat = Some(now);
        self.lease_id = lease.to_owned();
        Ok(self.generation)
    }
    /// Set visibility for the current lease. Ordering is independent of
    /// heartbeat delivery, and repeated background requests cannot renew it.
    pub fn set_visibility(
        &mut self,
        now: Instant,
        owner: &str,
        lease: &str,
        sequence: u64,
        background: bool,
    ) -> bool {
        self.expire_background(now);
        if !self.owned_by(owner, lease) || sequence == 0 || sequence < self.visibility_sequence {
            return false;
        }
        if sequence == self.visibility_sequence {
            return background == self.background_deadline.is_some();
        }
        self.visibility_sequence = sequence;
        if background {
            self.background_deadline
                .get_or_insert(now + BACKGROUND_GRACE);
        } else {
            self.background_deadline = None;
        }
        true
    }

    fn background_expired(&self, now: Instant) -> bool {
        self.background_deadline
            .is_some_and(|deadline| now >= deadline)
    }

    pub fn expire_background(&mut self, now: Instant) -> bool {
        if self.background_expired(now) {
            self.end_current_lease();
            return true;
        }
        false
    }

    fn clear_visibility(&mut self) {
        self.background_deadline = None;
        self.visibility_sequence = 0;
    }

    pub fn active(&self, generation: u64) -> bool {
        self.last_heartbeat.is_some()
            && self.generation == generation
            && !self.background_expired(Instant::now())
    }
    pub fn owned_by(&self, owner: &str, lease_id: &str) -> bool {
        self.last_heartbeat.is_some()
            && !self.lease_id.is_empty()
            && self.owner == owner
            && self.lease_id == lease_id
    }
    pub fn can_resume(&self, owner: &str, previous_lease: &str) -> bool {
        !self.locally_ended_leases.contains(previous_lease)
            && (self.owned_by(owner, previous_lease)
                || self.last_heartbeat.is_none()
                    && (!self.ended_lease_history_full
                        || self.interrupted_for(owner, previous_lease)))
    }
    pub fn close(&mut self) {
        if !self.lock_pending {
            self.lock_security_confirmed = false;
            self.lock_retry_at = None;
            self.lock_retry_delay = Duration::ZERO;
        }
        self.interrupted_lease = None;
        self.media.take();
        self.cursor_tracker.take();
        self.private_control.take();
        self.unlock_deadline = None;
        self.clear_visibility();
        self.last_heartbeat = None;
        self.owner.clear();
        self.display_resource = None;
        self.display_output = None;
        self.layout_changed = None;
        self.lease_id.clear();
        self.lock_pending = true;
        self.generation = self.generation.wrapping_add(1);
    }

    pub fn reserve_display_operation(
        &mut self,
        generation: u64,
        owner: &str,
        lease: &str,
    ) -> std::io::Result<()> {
        if self.display_operation.is_some()
            || !self.owned_by(owner, lease)
            || generation != self.generation
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation busy",
            ));
        }
        self.display_operation = Some((generation, owner.to_owned(), lease.to_owned()));
        self.display_operation_resource = None;
        Ok(())
    }

    pub fn reserve_initial_operation(&mut self, owner: &str, lease: &str) -> std::io::Result<u64> {
        if self.display_operation.is_some() || self.needs_lock() || !self.can_start(owner) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation busy",
            ));
        }
        let generation = self.generation.wrapping_add(1);
        // Publish the reserved generation immediately. close() increments it
        // again, so a stale worker cannot commit after the session is fenced.
        self.generation = generation;
        self.display_operation = Some((generation, owner.to_owned(), lease.to_owned()));
        self.display_operation_resource = None;
        Ok(generation)
    }

    pub fn set_display_operation_resource(
        &mut self,
        generation: u64,
        owner: &str,
        lease: &str,
        resource: String,
    ) -> std::io::Result<()> {
        if self
            .display_operation
            .as_ref()
            .is_some_and(|(g, o, l)| *g == generation && o == owner && l == lease)
        {
            self.display_operation_resource = Some(resource);
            Ok(())
        } else {
            Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation superseded",
            ))
        }
    }

    pub fn permits_initial_commit(&mut self, now: Instant) -> bool {
        self.expire_background(now);
        self.background_deadline.is_none()
    }

    #[cfg(test)]
    pub fn commit_initial_operation(
        &mut self,
        generation: u64,
        owner: &str,
        lease: &str,
        lock_on_disconnect: bool,
    ) -> std::io::Result<u64> {
        self.commit_initial_operation_with_policy(
            generation,
            owner,
            lease,
            lock_on_disconnect,
            || Ok(()),
        )
    }

    pub fn commit_initial_operation_with_policy(
        &mut self,
        generation: u64,
        owner: &str,
        lease: &str,
        lock_on_disconnect: bool,
        publish_policy: impl FnOnce() -> std::io::Result<()>,
    ) -> std::io::Result<u64> {
        if !self.permits_initial_commit(Instant::now())
            || !self.display_operation.as_ref().is_some_and(|(g, o, l)| {
                *g == generation && o == owner && l == lease && self.generation == generation
            })
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation superseded",
            ));
        }
        publish_policy()?;
        self.interrupted_lease = None;
        self.media.take();
        self.cursor_tracker.take();
        self.private_control.take();
        self.unlock_deadline = None;
        self.clear_visibility();
        self.generation = generation;
        self.last_heartbeat = Some(Instant::now());
        self.owner = owner.to_owned();
        self.lease_id = lease.to_owned();
        self.lock_on_disconnect = lock_on_disconnect;
        self.display_operation = None;
        self.display_operation_resource = None;
        Ok(generation)
    }

    /// Roll back a failed admission after its worker has returned. A stale
    /// worker may release its own reservation, but cannot close a newer owner.
    pub fn abort_initial_operation(
        &mut self,
        generation: u64,
        owner: &str,
        lease: &str,
        lock_on_disconnect: bool,
    ) -> bool {
        if !self
            .display_operation
            .as_ref()
            .is_some_and(|(g, o, l)| *g == generation && o == owner && l == lease)
        {
            return false;
        }
        if self.generation == generation {
            self.lock_on_disconnect = lock_on_disconnect;
            self.close();
        }
        self.release_display_operation(generation, owner, lease)
    }

    pub fn display_operation_valid(&self, generation: u64, owner: &str, lease: &str) -> bool {
        self.display_operation.as_ref().is_some_and(|(g, o, l)| {
            *g == generation && o == owner && l == lease && self.owned_by(owner, lease)
        })
    }

    /// Initial admission is reserved before a heartbeat/owner exists. It is
    /// still generation-fenced, but must not require the post-commit ownership
    /// predicate used by resize operations.
    pub fn initial_operation_valid(&self, generation: u64, owner: &str, lease: &str) -> bool {
        self.display_operation.as_ref().is_some_and(|(g, o, l)| {
            *g == generation && o == owner && l == lease && self.generation == generation
        })
    }

    pub fn finish_display_operation(&mut self, generation: u64, owner: &str, lease: &str) -> bool {
        if !self.display_operation_valid(generation, owner, lease) {
            return false;
        }
        self.display_operation = None;
        self.display_operation_resource = None;
        true
    }

    pub fn cancel_display_operation(&mut self, generation: u64, owner: &str, lease: &str) -> bool {
        if self
            .display_operation
            .as_ref()
            .is_some_and(|(g, o, l)| *g == generation && o == owner && l == lease)
        {
            self.display_operation = None;
            self.display_operation_resource = None;
            true
        } else {
            false
        }
    }
    /// Release a reservation after its external worker has definitely exited.
    /// This intentionally does not require the session generation to remain
    /// current: close() increments it to fence stale completion.
    pub fn release_display_operation(&mut self, generation: u64, owner: &str, lease: &str) -> bool {
        if self
            .display_operation
            .as_ref()
            .is_some_and(|(g, o, l)| *g == generation && o == owner && l == lease)
        {
            self.display_operation = None;
            self.display_operation_resource = None;
            true
        } else {
            false
        }
    }
    pub fn interrupt(&mut self) {
        if self.background_deadline.is_some() {
            self.end_current_lease();
            return;
        }
        let previous = self.last_heartbeat.and_then(|_| {
            (!self.owner.is_empty() && !self.lease_id.is_empty())
                .then(|| (self.owner.clone(), self.lease_id.clone()))
        });
        self.close();
        self.interrupted_lease = previous;
    }
    pub fn interrupted_for(&self, owner: &str, lease_id: &str) -> bool {
        self.last_heartbeat.is_none()
            && self
                .interrupted_lease
                .as_ref()
                .is_some_and(|(old_owner, old_lease)| old_owner == owner && old_lease == lease_id)
    }
    pub fn needs_lock(&self) -> bool {
        self.lock_pending
    }
    pub fn lock_retry_ready(&self, now: Instant) -> bool {
        self.lock_pending
            && self.display_operation.is_none()
            && self.lock_retry_at.is_none_or(|next| now >= next)
    }
    pub fn request_lock_retry(&mut self, generation: u64) -> std::io::Result<()> {
        if generation == 0
            || generation != self.generation
            || !self.lock_pending
            || self.controller().is_some()
            || self.display_operation.is_some()
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "recovery is not retryable",
            ));
        }
        self.lock_retry_at = Some(Instant::now());
        Ok(())
    }
    pub fn lock_retry_failed(&mut self, now: Instant) {
        let delay = if self.lock_retry_delay.is_zero() {
            Duration::from_secs(1)
        } else {
            (self.lock_retry_delay * 2).min(Duration::from_secs(30))
        };
        self.lock_retry_delay = delay;
        self.lock_retry_at = Some(now + delay);
    }
    pub fn lock_security_confirmed(&self) -> bool {
        self.lock_security_confirmed
    }
    pub fn lock_on_disconnect(&self) -> bool {
        self.lock_on_disconnect
    }
    pub fn set_lock_on_disconnect(&mut self, value: bool) {
        self.lock_on_disconnect = value;
    }
    pub fn confirm_lock_security(&mut self) {
        self.lock_security_confirmed = true;
    }
    pub fn media_owner(&self) -> Option<&str> {
        self.media.as_ref().map(|_| self.owner.as_str())
    }
    pub fn media_unhealthy(&mut self) -> bool {
        self.private_control
            .as_ref()
            .is_some_and(|control| !control.healthy())
            || self
                .media
                .as_mut()
                .is_some_and(crate::media::Media::unhealthy)
    }
    pub fn acknowledge_lock(&mut self) {
        self.lock_pending = false;
        self.lock_security_confirmed = false;
        self.lock_retry_at = None;
        self.lock_retry_delay = Duration::ZERO;
        self.mouse_buttons = 0;
    }
    pub fn expire(&mut self, now: Instant) -> bool {
        if self.expire_background(now) {
            return true;
        }
        if self.unlock_deadline.is_some_and(|deadline| now >= deadline)
            || self
                .last_heartbeat
                .is_some_and(|last| now.saturating_duration_since(last) > Duration::from_secs(15))
        {
            self.interrupt();
            true
        } else {
            false
        }
    }

    pub fn prepare_unlock(&mut self, now: Instant) {
        self.clear_visibility();
        self.interrupted_lease = None;
        self.media.take();
        self.cursor_tracker.take();
        self.private_control.take();
        self.generation = self.generation.wrapping_add(1);
        self.last_heartbeat = None;
        self.owner.clear();
        self.lease_id.clear();
        self.unlock_deadline = Some(now + Duration::from_secs(15));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ticket_replay_and_cancellation_are_fenced_by_owner_and_worker_lifetime() {
        let now = Instant::now();
        let mut state = Session::default();
        assert!(state.prepare_ticket(now, "phone", "early"));
        assert_eq!(state.cancel_ticket(now, "other", "early"), None);
        assert_eq!(state.cancel_ticket(now, "phone", "early"), Some(true));
        assert!(matches!(
            state.start_ticket(now, "phone", "early"),
            super::Startup::Reject
        ));
        assert!(state.prepare_ticket(now, "phone", "late"));
        assert!(matches!(
            state.start_ticket(now, "other", "late"),
            super::Startup::Reject
        ));
        assert!(matches!(
            state.start_ticket(now, "phone", "late"),
            super::Startup::Begin
        ));
        assert!(matches!(
            state.start_ticket(now, "phone", "late"),
            super::Startup::Reject
        ));
        let generation = state.reserve_initial_operation("phone", "late").unwrap();
        state
            .commit_initial_operation(generation, "phone", "late", true)
            .unwrap();
        assert_eq!(state.cancel_ticket(now, "phone", "late"), Some(false));
        assert!(!state.active(generation));
        assert!(!state.ticket_allows_start("phone", "late"));
        let worker_reaped = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        state.watch_ticket_worker("late", worker_reaped.clone());
        assert!(!state.finish_ticket("late", None));
        assert_eq!(state.cancel_ticket(now, "phone", "late"), Some(false));
        state.acknowledge_lock();
        assert_eq!(state.cancel_ticket(now, "phone", "late"), Some(false));
        worker_reaped.store(true, std::sync::atomic::Ordering::Release);
        assert_eq!(state.cancel_ticket(now, "phone", "late"), Some(true));
        assert!(state.prepare_ticket(now, "phone", "expired"));
        assert!(matches!(
            state.start_ticket(now + super::TICKET_TTL, "phone", "expired"),
            super::Startup::Reject
        ));
    }

    #[test]
    fn expired_ticket_can_cancel_its_lease_but_cannot_replay() {
        let now = Instant::now();
        let mut state = Session::default();
        assert!(state.prepare_ticket(now, "phone", "ticket"));
        assert!(matches!(
            state.start_ticket(now, "phone", "ticket"),
            Startup::Begin
        ));
        let generation = state.start(now, "phone", "ticket").unwrap();
        assert!(state.finish_ticket("ticket", Some(serde_json::json!({}))));
        let later = now + TICKET_TTL;
        assert!(state.prepare_ticket(later, "other", "next"));
        assert!(matches!(
            state.start_ticket(later, "phone", "ticket"),
            Startup::Reject
        ));
        assert!(state.cancel_ticket(later, "phone", "ticket").is_some());
        assert!(!state.active(generation));
    }

    #[test]
    fn pending_cancellation_survives_admission_expiry_and_has_a_bounded_receipt() {
        let now = Instant::now();
        let mut state = Session::default();
        assert!(state.prepare_ticket(now, "phone", "ticket"));
        assert!(matches!(
            state.start_ticket(now, "phone", "ticket"),
            Startup::Begin
        ));
        let reaped = Arc::new(AtomicBool::new(false));
        state.watch_ticket_worker("ticket", reaped.clone());
        assert!(state.finish_ticket("ticket", None));
        assert_eq!(state.cancel_ticket(now, "phone", "ticket"), Some(false));
        let later = now + TICKET_TTL;
        assert!(state.prepare_ticket(later, "other", "next"));
        assert_eq!(state.cancel_ticket(later, "phone", "ticket"), Some(false));
        reaped.store(true, Ordering::Release);
        assert!(state.prepare_ticket(later, "other", "sweep"));
        assert_eq!(state.cancel_ticket(later, "phone", "ticket"), Some(true));
        assert!(state.prepare_ticket(later + TICKET_TTL, "other", "expired"));
        assert_eq!(
            state.cancel_ticket(later + TICKET_TTL, "phone", "ticket"),
            None
        );
    }

    #[test]
    fn a_second_local_end_keeps_the_first_resume_fenced() {
        let now = Instant::now();
        let mut state = Session::default();
        for lease in ["first", "second"] {
            let generation = state.start(now, "phone", lease).unwrap();
            state.take_back_control(generation).unwrap();
            state.acknowledge_lock();
        }
        assert!(!state.can_resume("phone", "first"));
        assert!(!state.can_resume("phone", "second"));
        assert!(state.can_resume("phone", "unrelated"));
    }

    #[test]
    fn backgrounding_after_reservation_keeps_the_previous_lease_and_policy() {
        let now = Instant::now();
        let mut state = Session::default();
        state.start(now, "phone", "old").unwrap();
        let generation = state.reserve_initial_operation("phone", "new").unwrap();
        assert!(state.set_visibility(now, "phone", "old", 1, true));
        assert!(!state.permits_initial_commit(now));
        assert!(state.release_display_operation(generation, "phone", "new"));
        assert!(state.owned_by("phone", "old"));
        assert!(state.lock_on_disconnect());
        assert!(!state.needs_lock());
        assert!(state.expire_background(now + BACKGROUND_GRACE));
        assert!(state.needs_lock());
        assert!(state.lock_on_disconnect());
    }

    #[test]
    fn background_deadline_ignores_heartbeats_and_retries() {
        let now = Instant::now();
        let mut session = Session::default();
        session
            .start_with_policy(now, "phone", "lease-a", false)
            .unwrap();
        assert!(session.set_visibility(now, "phone", "lease-a", 1, true));
        assert!(session.set_visibility(now + Duration::from_secs(49), "phone", "lease-a", 1, true));
        assert!(session.set_visibility(now + Duration::from_secs(50), "phone", "lease-a", 2, true));
        assert!(session.heartbeat(now + Duration::from_secs(59), "phone", "lease-a"));
        assert!(!session.heartbeat(now + BACKGROUND_GRACE, "phone", "lease-a"));
        assert!(!session.can_resume("phone", "lease-a"));
        assert!(session.needs_lock());
        assert!(!session.lock_on_disconnect());
    }

    #[test]
    fn visibility_resume_requires_the_current_lease_and_fresh_sequence() {
        let now = Instant::now();
        let mut session = Session::default();
        session.start(now, "phone", "lease-a").unwrap();
        assert!(session.set_visibility(now, "phone", "lease-a", 2, true));
        assert!(!session.set_visibility(now, "other", "lease-a", 3, false));
        assert!(!session.set_visibility(now, "phone", "lease-other", 3, false));
        assert!(!session.set_visibility(now, "phone", "lease-a", 1, false));
        assert!(session.set_visibility(now, "phone", "lease-a", 3, false));
        assert!(!session.expire_background(now + BACKGROUND_GRACE));
        assert!(!session.set_visibility(now, "phone", "lease-a", 2, true));
        assert!(session.set_visibility(now, "phone", "lease-a", 4, true));
        assert!(!session.set_visibility(now + BACKGROUND_GRACE, "phone", "lease-a", 5, false));
        assert!(session.needs_lock() && session.lock_on_disconnect());
    }

    #[test]
    fn aborted_initial_admission_fences_and_retains_recovery_for_both_policies() {
        for policy in [true, false] {
            let mut state = Session::default();
            state.set_mouse_buttons(5);
            let generation = state.reserve_initial_operation("phone", "lease").unwrap();
            assert!(state.abort_initial_operation(generation, "phone", "lease", policy));
            assert!(state.display_operation.is_none());
            assert!(state.needs_lock());
            assert_eq!(state.generation(), generation + 1);
            assert_eq!(state.lock_on_disconnect(), policy);
            assert_eq!(state.mouse_buttons(), 5);
            assert!(state
                .commit_initial_operation(generation, "phone", "lease", policy)
                .is_err());
            assert!(state.reserve_initial_operation("new", "new").is_err());
            state.acknowledge_lock();
            assert!(state.reserve_initial_operation("new", "new").is_ok());
        }
    }

    #[test]
    fn obsolete_admission_abort_releases_without_resetting_current_recovery() {
        let mut state = Session::default();
        let old = state.reserve_initial_operation("phone", "lease").unwrap();
        state.close();
        let current = state.generation();
        state.set_lock_on_disconnect(false);
        state.confirm_lock_security();
        assert!(state.abort_initial_operation(old, "phone", "lease", true));
        assert_eq!(state.generation(), current);
        assert!(state.lock_security_confirmed());
        assert!(!state.lock_on_disconnect());
        assert!(state.display_operation.is_none());
        assert!(!state.abort_initial_operation(old, "phone", "lease", true));
    }

    #[test]
    fn foreign_or_stale_reservations_cannot_be_aborted() {
        let mut state = Session::default();
        let generation = state.reserve_initial_operation("phone", "lease").unwrap();
        for (g, owner, lease) in [
            (generation, "other", "lease"),
            (generation, "phone", "other"),
            (generation + 1, "phone", "lease"),
        ] {
            assert!(!state.abort_initial_operation(g, owner, lease, true));
        }
        assert!(state.initial_operation_valid(generation, "phone", "lease"));
        assert!(!state.needs_lock());
    }

    #[test]
    fn recovery_retries_back_off_and_preserve_confirmation_until_cleanup() {
        let now = Instant::now();
        let mut state = Session::default();
        state.start(now, "phone", "lease").unwrap();
        state.close();
        assert!(state.lock_retry_ready(now));
        state.confirm_lock_security();
        let mut time = now;
        for seconds in [1, 2, 4, 8, 16, 30, 30] {
            state.lock_retry_failed(time);
            assert!(!state.lock_retry_ready(time + Duration::from_millis(200)));
            assert!(!state
                .lock_retry_ready(time + Duration::from_secs(seconds) - Duration::from_nanos(1)));
            time += Duration::from_secs(seconds);
            assert!(state.lock_retry_ready(time));
        }
        state.close(); // a duplicate close must not forget recovery progress
        assert!(state.lock_security_confirmed());
        assert!(state.needs_lock());
        state.acknowledge_lock();
        assert!(!state.lock_security_confirmed());
        assert!(!state.lock_retry_ready(time));
        state.start(time, "phone", "new-lease").unwrap();
        state.close();
        assert!(!state.lock_security_confirmed());
        assert!(state.lock_retry_ready(time));
    }
    #[test]
    fn managed_controller_and_geometry_epochs_are_exclusive_and_rate_bounded() {
        let now = Instant::now();
        let mut state = Session::default();
        let first = state.start(now, "phone", "first-epoch").unwrap();
        let layout = crate::display::Layout {
            width: 800,
            height: 1200,
            scale: 100,
        };
        state.display_resource = Some("private-resource".into());
        state.display_output = Some(crate::display::Output {
            name: "managed".into(),
            layout,
        });
        state.layout_changed = Some(now);
        assert!(state.start(now, "other", "stolen-epoch").is_err());
        assert!(state.active(first));
        let changed = Some(crate::display::Layout {
            width: 1200,
            height: 800,
            scale: 100,
        });
        assert!(state.layout_rate_limited(changed, now + Duration::from_millis(299)));
        assert!(!state.layout_rate_limited(changed, now + Duration::from_millis(300)));
        assert!(!state.layout_rate_limited(Some(layout), now));
        state.start(now, "phone", "second-epoch").unwrap();
        assert!(!state.active(first));
        assert!(!state.owned_by("phone", "first-epoch"));
        assert_eq!(state.display_resource.as_deref(), Some("private-resource"));
        state.close();
        assert!(state.display_resource.is_none());
        assert!(state.display_output.is_none());
    }
    #[test]
    fn only_the_interrupted_owner_can_identify_a_recoverable_lease() {
        let now = Instant::now();
        let mut state = Session::default();
        state.start(now, "phone", "lease-a").unwrap();
        state.interrupt();
        assert!(state.interrupted_for("phone", "lease-a"));
        assert!(!state.owned_by("phone", "lease-a"));
        assert!(!state.interrupted_for("other", "lease-a"));
        assert!(!state.interrupted_for("phone", "guessed"));
        state.acknowledge_lock();
        assert!(state.interrupted_for("phone", "lease-a"));
        state.start(now, "other", "lease-b").unwrap();
        assert!(!state.interrupted_for("phone", "lease-a"));
        assert!(!state.can_resume("phone", "lease-a"));
        assert!(!state.can_resume("other", "lease-a"));
        assert!(state.can_resume("other", "lease-b"));
        assert!(state.owned_by("other", "lease-b"));
        state.close();
        assert!(!state.interrupted_for("other", "lease-b"));
        assert!(state.can_resume("phone", "lease-a"));
    }
    #[test]
    fn expired_session_can_recover_but_explicit_close_and_new_unlock_cannot() {
        let now = Instant::now();
        let mut state = Session::default();
        state.start(now, "phone", "lease-a").unwrap();
        assert!(state.expire(now + Duration::from_secs(16)));
        assert!(state.interrupted_for("phone", "lease-a"));
        state.prepare_unlock(now + Duration::from_secs(17));
        assert!(!state.interrupted_for("phone", "lease-a"));
        state.start(now, "phone", "lease-b").unwrap();
        state.close();
        assert!(!state.interrupted_for("phone", "lease-b"));
    }
    #[test]
    fn abandoned_unlock_relocks_and_cannot_be_kept_alive_without_a_stream() {
        let now = Instant::now();
        let mut session = Session::default();
        session.prepare_unlock(now);
        assert!(!session.heartbeat(now, "device", "guessed-lease"));
        assert!(!session.expire(now + Duration::from_secs(14)));
        assert!(session.expire(now + Duration::from_secs(15)));
        assert!(session.needs_lock());
        session.acknowledge_lock();
        session.prepare_unlock(now);
        let generation = session
            .start(now + Duration::from_secs(2), "device", "real-lease")
            .unwrap();
        assert!(session.active(generation));
        assert!(!session.expire(now + Duration::from_secs(16)));
        assert!(session.expire(now + Duration::from_secs(18)));
    }
    #[test]
    fn only_heartbeats_extend_liveness_and_close_invalidates_streams() {
        let now = Instant::now();
        let mut session = Session::default();
        assert!(!session.heartbeat(now, "phone", "lease-a"));
        assert!(!session.owned_by("phone", "lease-a"));
        let stream = session.start(now, "phone", "lease-a").unwrap();
        assert!(session.active(stream));
        assert!(session.owned_by("phone", "lease-a"));
        assert!(!session.heartbeat(now + Duration::from_secs(10), "other-device", "lease-a"));
        assert!(!session.heartbeat(now + Duration::from_secs(10), "phone", "wrong-lease"));
        assert!(session.heartbeat(now + Duration::from_secs(10), "phone", "lease-a"));
        assert!(!session.expire(now + Duration::from_secs(20)));
        assert!(session.expire(now + Duration::from_secs(26)));
        assert!(!session.active(stream));
        assert!(!session.heartbeat(now + Duration::from_secs(27), "phone", "lease-a"));
        assert!(!session.owned_by("phone", "lease-a"));
        assert!(session.needs_lock());
        session.acknowledge_lock();
        assert!(!session.needs_lock());
        let next = session
            .start(now + Duration::from_secs(28), "phone", "lease-b")
            .unwrap();
        assert!(!session.active(stream));
        assert!(session.active(next));
        assert!(!session.heartbeat(now + Duration::from_secs(29), "phone", "lease-a"));
        assert!(!session.owned_by("phone", "lease-a"));
        assert!(session.owned_by("phone", "lease-b"));
        session.close();
        assert!(!session.active(next));
        assert!(!session.owned_by("phone", "lease-b"));
        assert!(!session.heartbeat(now + Duration::from_secs(30), "phone", "lease-b"));
        assert!(session.needs_lock());
    }

    #[test]
    fn held_buttons_survive_close_until_cleanup_is_confirmed() {
        let mut session = Session::default();
        session.start(Instant::now(), "phone", "lease").unwrap();
        session.set_mouse_buttons(3);
        session.close();
        assert_eq!(session.mouse_buttons(), 3);
        session.acknowledge_lock();
        assert_eq!(session.mouse_buttons(), 0);
    }

    #[test]
    fn display_operation_reservation_does_not_block_heartbeat_and_stale_commit_is_rejected() {
        let now = Instant::now();
        let mut session = Session::default();
        let generation = session.start(now, "phone", "lease-a").unwrap();
        session
            .reserve_display_operation(generation, "phone", "lease-a")
            .unwrap();
        assert!(session.heartbeat(now + Duration::from_millis(50), "phone", "lease-a"));
        assert!(!session.finish_display_operation(generation.wrapping_sub(1), "phone", "lease-a"));
        session.close();
        assert!(!session.display_operation_valid(generation, "phone", "lease-a"));
    }

    #[test]
    fn only_current_owner_can_reserve_display_operation() {
        let mut session = Session::default();
        let generation = session.start(Instant::now(), "phone", "lease-a").unwrap();
        assert!(session
            .reserve_display_operation(generation, "phone", "lease-a")
            .is_ok());
        assert!(session
            .reserve_display_operation(generation, "other", "lease-b")
            .is_err());
    }

    #[test]
    fn initial_reservation_fences_competing_start_until_commit() {
        let mut session = Session::default();
        let generation = session
            .reserve_initial_operation("phone", "lease-a")
            .unwrap();
        assert!(session
            .reserve_initial_operation("other", "lease-b")
            .is_err());
        assert!(session
            .commit_initial_operation(generation, "phone", "lease-a", true)
            .is_ok());
        assert!(session.owned_by("phone", "lease-a"));
    }

    #[test]
    fn blocked_worker_does_not_block_status_and_release_cannot_commit_after_close() {
        use std::sync::{Arc, Barrier, Mutex as ThreadMutex};
        use std::thread;
        let session = Arc::new(ThreadMutex::new(Session::default()));
        let generation = session
            .lock()
            .unwrap()
            .reserve_initial_operation("phone", "lease-a")
            .unwrap();
        let barrier = Arc::new(Barrier::new(2));
        let status_session = Arc::clone(&session);
        let status_barrier = Arc::clone(&barrier);
        let status = thread::spawn(move || {
            status_barrier.wait();
            status_session.lock().unwrap().display_operation.is_some()
        });
        barrier.wait();
        assert!(status.join().unwrap());
        let mut state = session.lock().unwrap();
        state.close();
        assert!(state.needs_lock());
        assert!(!state.lock_retry_ready(Instant::now()));
        assert!(state
            .commit_initial_operation(generation, "phone", "lease-a", true)
            .is_err());
        assert!(state.release_display_operation(generation, "phone", "lease-a"));
        assert!(state.lock_retry_ready(Instant::now()));
    }

    #[test]
    fn disconnect_policy_is_negotiated_once_and_survives_closed_generation() {
        let now = Instant::now();
        let mut session = Session::default();
        assert!(session.lock_on_disconnect());
        let generation = session
            .start_with_policy(now, "phone", "lease", false)
            .unwrap();
        assert!(session.active(generation));
        assert!(!session.lock_on_disconnect());
        session.close();
        assert!(!session.lock_on_disconnect());
        session.acknowledge_lock();
        session
            .start_with_policy(now, "phone", "next", true)
            .unwrap();
        assert!(session.lock_on_disconnect());
    }
}
