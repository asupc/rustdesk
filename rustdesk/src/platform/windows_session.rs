use std::{fmt, future::Future};

// WTSGetActiveConsoleSessionId returns 0xFFFFFFFF (u32::MAX) when no session
// is attached to the physical console, including transiently during lock/unlock
// desktop switches.
pub const INVALID_WINDOWS_SESSION_ID: u32 = u32::MAX;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InvalidWindowsSessionIdError(pub u32);

impl fmt::Display for InvalidWindowsSessionIdError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "invalid Windows session id: {}", self.0)
    }
}

impl std::error::Error for InvalidWindowsSessionIdError {}

#[inline]
pub const fn is_valid_windows_session_id(session_id: u32) -> bool {
    session_id != INVALID_WINDOWS_SESSION_ID
}

#[inline]
pub const fn valid_windows_session_id(session_id: u32) -> Option<u32> {
    if is_valid_windows_session_id(session_id) {
        Some(session_id)
    } else {
        None
    }
}

#[inline]
pub fn should_poll_active_session(
    current_session_id: u32,
    available_session_ids: &[u32],
    share_rdp: bool,
) -> bool {
    !is_valid_windows_session_id(current_session_id)
        || !available_session_ids.contains(&current_session_id)
        || !share_rdp
}

#[inline]
pub fn next_valid_session_transition(
    current_session_id: u32,
    candidate_session_id: u32,
) -> Option<u32> {
    if is_valid_windows_session_id(candidate_session_id)
        && candidate_session_id != current_session_id
    {
        Some(candidate_session_id)
    } else {
        None
    }
}

#[inline]
pub fn poll_next_session_id<F>(
    current_session_id: u32,
    available_session_ids: &[u32],
    share_rdp: bool,
    get_active_session: F,
) -> Option<u32>
where
    F: FnOnce() -> u32,
{
    if !should_poll_active_session(current_session_id, available_session_ids, share_rdp) {
        return None;
    }
    next_valid_session_transition(current_session_id, get_active_session())
}

#[inline]
pub fn resolve_expected_active_session_id<AvailFn, ActiveFn>(
    current_session_id: u32,
    is_session_available: AvailFn,
    get_active_session: ActiveFn,
) -> Option<u32>
where
    AvailFn: FnOnce(u32) -> bool,
    ActiveFn: FnOnce() -> u32,
{
    if is_valid_windows_session_id(current_session_id) && is_session_available(current_session_id) {
        return Some(current_session_id);
    }
    valid_windows_session_id(get_active_session())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TimeoutSessionAction {
    Skip,
    KeepCurrent,
    SwitchTo(u32),
}

#[inline]
pub fn resolve_timeout_session_action(
    current_session_id: u32,
    stored_usid: Option<u32>,
    polled_session_id: u32,
) -> TimeoutSessionAction {
    if !is_valid_windows_session_id(polled_session_id) {
        return TimeoutSessionAction::Skip;
    }
    if polled_session_id != current_session_id
        && (!is_valid_windows_session_id(current_session_id)
            || stored_usid != Some(current_session_id))
    {
        TimeoutSessionAction::SwitchTo(polled_session_id)
    } else {
        TimeoutSessionAction::KeepCurrent
    }
}

pub async fn launch_server_guarded<T, E, CloseFn, CloseFut, LaunchFn>(
    session_id: u32,
    close_first: bool,
    send_close: CloseFn,
    launch: LaunchFn,
) -> Result<T, E>
where
    CloseFn: FnOnce() -> CloseFut,
    CloseFut: Future<Output = ()>,
    LaunchFn: FnOnce(u32) -> Result<T, E>,
    E: From<InvalidWindowsSessionIdError>,
{
    if !is_valid_windows_session_id(session_id) {
        return Err(InvalidWindowsSessionIdError(session_id).into());
    }
    if close_first {
        send_close().await;
    }
    launch(session_id)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        cell::RefCell,
        sync::Arc,
        task::{Context, Poll, Wake, Waker},
    };

    struct NoopWake;

    impl Wake for NoopWake {
        fn wake(self: Arc<Self>) {}
    }

    fn block_on_ready<F: Future>(future: F) -> F::Output {
        let waker = Waker::from(Arc::new(NoopWake));
        let mut cx = Context::from_waker(&waker);
        let mut pinned = Box::pin(future);
        match pinned.as_mut().poll(&mut cx) {
            Poll::Ready(output) => output,
            Poll::Pending => panic!("expected test future to resolve immediately"),
        }
    }

    #[test]
    fn transient_invalid_session_during_desktop_switch_does_not_restart_server() {
        let mut session_id = 2;
        let mut close_count = 0usize;
        let mut launch_sessions = Vec::new();

        // Loop top sees transient MAX (both when share_rdp is off and when sids is empty).
        for (available, share_rdp) in [(&[][..], true), (&[2][..], false), (&[][..], false)] {
            if let Some(next) =
                poll_next_session_id(session_id, available, share_rdp, || INVALID_WINDOWS_SESSION_ID)
            {
                session_id = next;
                close_count += 1;
                launch_sessions.push(next);
            }
        }
        assert_eq!(session_id, 2);
        assert_eq!(close_count, 0);
        assert!(launch_sessions.is_empty());

        // Timeout polling during transient MAX skips without touching server.
        assert_eq!(
            resolve_timeout_session_action(session_id, None, INVALID_WINDOWS_SESSION_ID),
            TimeoutSessionAction::Skip
        );

        // Once desktop switch finishes and session 2 returns, neither loop top nor timeout restarts.
        assert_eq!(poll_next_session_id(session_id, &[2], false, || 2), None);
        assert_eq!(poll_next_session_id(session_id, &[2], true, || 2), None);
        assert_eq!(
            resolve_timeout_session_action(session_id, None, 2),
            TimeoutSessionAction::KeepCurrent
        );
        assert_eq!(session_id, 2);
        assert_eq!(close_count, 0);
        assert!(launch_sessions.is_empty());
    }

    #[test]
    fn initial_invalid_session_waits_and_launches_once_valid_session_appears() {
        let mut session_id = INVALID_WINDOWS_SESSION_ID;
        let mut launched = Vec::new();

        // Startup does not launch when initial session is MAX.
        if let Some(initial) = valid_windows_session_id(session_id) {
            launched.push(initial);
        }
        assert!(launched.is_empty());

        // Repeated MAX polls stay idle.
        assert_eq!(
            poll_next_session_id(session_id, &[], true, || INVALID_WINDOWS_SESSION_ID),
            None
        );
        assert_eq!(
            resolve_timeout_session_action(session_id, None, INVALID_WINDOWS_SESSION_ID),
            TimeoutSessionAction::Skip
        );

        // Loop top picks up first valid session and launches.
        let next = poll_next_session_id(session_id, &[2], true, || 2);
        assert_eq!(next, Some(2));
        if let Some(valid) = next {
            session_id = valid;
            launched.push(valid);
        }
        assert_eq!(session_id, 2);
        assert_eq!(launched, vec![2]);

        // Timeout path also recovers from initial MAX if top-of-loop saw MAX first.
        assert_eq!(
            resolve_timeout_session_action(INVALID_WINDOWS_SESSION_ID, None, 2),
            TimeoutSessionAction::SwitchTo(2)
        );
    }

    #[test]
    fn real_valid_session_changes_and_rdp_or_usid_rules_are_preserved() {
        // share_rdp=true keeps current available session without polling active session.
        let mut polled = false;
        assert_eq!(
            poll_next_session_id(2, &[2, 3], true, || {
                polled = true;
                3
            }),
            None
        );
        assert!(!polled);

        // share_rdp=false switches from valid session 2 to valid session 3.
        assert_eq!(poll_next_session_id(2, &[2, 3], false, || 3), Some(3));

        // share_rdp=true switches when session 2 disappears from available sessions.
        assert_eq!(poll_next_session_id(2, &[3], true, || 3), Some(3));

        // Timeout path switches on real valid session change unless pinned by stored_usid.
        assert_eq!(
            resolve_timeout_session_action(2, None, 3),
            TimeoutSessionAction::SwitchTo(3)
        );
        assert_eq!(
            resolve_timeout_session_action(2, Some(2), 3),
            TimeoutSessionAction::KeepCurrent
        );

        // IPC UserSid accepts real session switches and ignores MAX.
        assert_eq!(next_valid_session_transition(2, 3), Some(3));
        assert_eq!(
            next_valid_session_transition(2, INVALID_WINDOWS_SESSION_ID),
            None
        );
        assert_eq!(next_valid_session_transition(2, 2), None);
    }

    #[test]
    fn launch_server_guard_rejects_invalid_session_before_sending_close() {
        let events = RefCell::new(Vec::new());
        let err = block_on_ready(launch_server_guarded::<(), InvalidWindowsSessionIdError, _, _, _>(
            INVALID_WINDOWS_SESSION_ID,
            true,
            || async {
                events.borrow_mut().push("close");
            },
            |_| {
                events.borrow_mut().push("launch");
                Ok(())
            },
        ))
        .unwrap_err();
        assert_eq!(err, InvalidWindowsSessionIdError(INVALID_WINDOWS_SESSION_ID));
        assert!(events.borrow().is_empty());

        let valid_close_events = RefCell::new(Vec::new());
        let launched_sid =
            block_on_ready(launch_server_guarded::<u32, InvalidWindowsSessionIdError, _, _, _>(
                2,
                true,
                || async {
                    valid_close_events.borrow_mut().push("close");
                },
                |sid| {
                    valid_close_events.borrow_mut().push("launch");
                    Ok(sid)
                },
            ))
            .expect("valid session should launch");
        assert_eq!(launched_sid, 2);
        assert_eq!(*valid_close_events.borrow(), vec!["close", "launch"]);

        let no_close_events = RefCell::new(Vec::new());
        let launched_sid =
            block_on_ready(launch_server_guarded::<u32, InvalidWindowsSessionIdError, _, _, _>(
                3,
                false,
                || async {
                    no_close_events.borrow_mut().push("close");
                },
                |sid| {
                    no_close_events.borrow_mut().push("launch");
                    Ok(sid)
                },
            ))
            .expect("valid session should launch without close");
        assert_eq!(launched_sid, 3);
        assert_eq!(*no_close_events.borrow(), vec!["launch"]);
    }

    #[test]
    fn expected_active_session_for_ipc_auth_never_returns_invalid_session_id() {
        assert_eq!(
            resolve_expected_active_session_id(
                INVALID_WINDOWS_SESSION_ID,
                |_| true,
                || INVALID_WINDOWS_SESSION_ID,
            ),
            None
        );
        assert_eq!(
            resolve_expected_active_session_id(
                2,
                |_| false,
                || INVALID_WINDOWS_SESSION_ID,
            ),
            None
        );
        assert_eq!(
            resolve_expected_active_session_id(2, |sid| sid == 2, || INVALID_WINDOWS_SESSION_ID),
            Some(2)
        );
        assert_eq!(
            resolve_expected_active_session_id(INVALID_WINDOWS_SESSION_ID, |_| true, || 2),
            Some(2)
        );
    }
}
