//! Bounded outgoing queue of a connection. Urgent frames overtake ordinary ones.

use std::collections::VecDeque;
use std::io::Write;
use std::sync::{Condvar, Mutex};
use std::time::Duration;

pub struct Outbox<T> {
    state: Mutex<State<T>>,
    changed: Condvar,
    capacity: usize,
}

struct State<T> {
    urgent: VecDeque<T>,
    ordinary: VecDeque<T>,
    closed: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Rejected {
    Full,
    Closed,
}

impl<T> Outbox<T> {
    pub fn new(capacity: usize) -> Self {
        Self {
            state: Mutex::new(State {
                urgent: VecDeque::new(),
                ordinary: VecDeque::new(),
                closed: false,
            }),
            changed: Condvar::new(),
            capacity,
        }
    }

    pub fn push(&self, item: T) -> Result<(), Rejected> {
        self.add(item, false, self.capacity)
    }

    /// For cancellations: accepted when the queue is full, but never ahead of the call they refer to.
    pub fn push_reserved(&self, item: T) -> Result<(), Rejected> {
        self.add(item, false, self.capacity + self.capacity / 4)
    }

    /// For acknowledgements and other control frames that do not depend on the order.
    pub fn push_urgent(&self, item: T) -> Result<(), Rejected> {
        self.add(item, true, self.capacity)
    }

    fn add(&self, item: T, urgent: bool, capacity: usize) -> Result<(), Rejected> {
        let mut state = self.state.lock().unwrap();
        if state.closed {
            return Err(Rejected::Closed);
        }
        let queue = if urgent { &mut state.urgent } else { &mut state.ordinary };
        if queue.len() >= capacity {
            return Err(Rejected::Full);
        }
        queue.push_back(item);
        // Not only the writer waits, and the others would swallow a single wake-up.
        self.changed.notify_all();
        Ok(())
    }

    /// Blocks for the next item. Returns `None` once the queue is closed and empty.
    pub fn pop(&self) -> Option<T> {
        let mut state = self.state.lock().unwrap();
        loop {
            if let Some(item) = state.urgent.pop_front() {
                return Some(item);
            }
            if let Some(item) = state.ordinary.pop_front() {
                return Some(item);
            }
            if state.closed {
                return None;
            }
            state = self.changed.wait(state).unwrap();
        }
    }

    /// Waits this long at most. Returns whether the queue is closed.
    pub fn wait_closed(&self, timeout: Duration) -> bool {
        let waiting = self
            .changed
            .wait_timeout_while(self.state.lock().unwrap(), timeout, |state| !state.closed);
        waiting.unwrap().0.closed
    }

    /// Accepts nothing more. Items already queued can still be taken.
    pub fn close(&self) {
        self.state.lock().unwrap().closed = true;
        self.changed.notify_all();
    }

    /// Closes the queue and drops what is left.
    pub fn abort(&self) {
        let mut state = self.state.lock().unwrap();
        state.closed = true;
        state.urgent.clear();
        state.ordinary.clear();
        self.changed.notify_all();
    }
}

impl Outbox<Vec<u8>> {
    /// Writes until the queue is closed or the stream breaks.
    pub fn drain_to(&self, output: &mut impl Write) {
        while let Some(bytes) = self.pop() {
            if output.write_all(&bytes).and_then(|()| output.flush()).is_err() {
                self.abort();
                return;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urgent_items_overtake_and_limits_apply_separately() {
        let outbox = Outbox::new(4);
        (1..=4).for_each(|item| outbox.push(item).unwrap());
        assert_eq!(outbox.push(5), Err(Rejected::Full));
        outbox.push_reserved(6).unwrap();
        assert_eq!(outbox.push_reserved(7), Err(Rejected::Full));
        outbox.push_urgent(8).unwrap();
        outbox.close();
        assert_eq!(outbox.push(9), Err(Rejected::Closed));
        let items: Vec<_> = std::iter::from_fn(|| outbox.pop()).collect();
        assert_eq!(items, [8, 1, 2, 3, 4, 6]);
    }
}
