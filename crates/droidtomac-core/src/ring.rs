//! Lock-free SPSC audio ring buffer built on `rtrb`.
//!
//! Designed to sit between the network receive thread (producer) and the
//! real-time audio output callback (consumer). Neither side allocates or locks.

use rtrb::{Consumer, Producer, RingBuffer};

/// Create a lock-free SPSC audio ring buffer with the requested capacity in samples.
pub fn audio_ring_buffer(capacity_samples: usize) -> (AudioRingProducer, AudioRingConsumer) {
    let cap = capacity_samples.max(1);
    let (prod, cons) = RingBuffer::<f32>::new(cap);
    (
        AudioRingProducer {
            inner: prod,
            capacity: cap,
        },
        AudioRingConsumer {
            inner: cons,
            capacity: cap,
        },
    )
}

/// Producer half of the lock-free audio ring buffer (used on the network thread).
pub struct AudioRingProducer {
    inner: Producer<f32>,
    capacity: usize,
}

impl AudioRingProducer {
    /// Total sample capacity of the ring buffer.
    #[inline]
    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Number of free sample slots available for writing.
    #[inline]
    pub fn free_slots(&self) -> usize {
        self.inner.slots()
    }

    /// Approximate number of samples currently queued in the ring buffer.
    #[inline]
    pub fn filled_slots(&self) -> usize {
        self.capacity.saturating_sub(self.inner.slots())
    }

    /// Push as many samples from `samples` as fit without blocking or allocating.
    /// Returns the number of samples actually pushed.
    pub fn push_slice(&mut self, samples: &[f32]) -> usize {
        let available = self.inner.slots().min(samples.len());
        if available == 0 {
            return 0;
        }
        match self.inner.write_chunk_uninit(available) {
            Ok(chunk) => {
                chunk.fill_from_iter(samples[..available].iter().copied());
                available
            }
            Err(_) => 0,
        }
    }

    /// Push the entire slice only if there is enough free space, returning `true` on success.
    pub fn push_all_or_drop(&mut self, samples: &[f32]) -> bool {
        if self.inner.slots() < samples.len() {
            return false;
        }
        self.push_slice(samples) == samples.len()
    }
}

/// Consumer half of the lock-free audio ring buffer (used inside the real-time audio callback).
pub struct AudioRingConsumer {
    inner: Consumer<f32>,
    capacity: usize,
}

impl AudioRingConsumer {
    /// Total sample capacity of the ring buffer.
    #[inline]
    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Number of samples currently available to read.
    #[inline]
    pub fn filled_slots(&self) -> usize {
        self.inner.slots()
    }

    /// Pop a single sample without blocking or allocating.
    #[inline]
    pub fn pop_one(&mut self) -> Option<f32> {
        self.inner.pop().ok()
    }

    /// Pop up to `dst.len()` samples into `dst`, returning the number of samples read.
    pub fn pop_slice(&mut self, dst: &mut [f32]) -> usize {
        let available = self.inner.slots().min(dst.len());
        if available == 0 {
            return 0;
        }
        match self.inner.read_chunk(available) {
            Ok(chunk) => {
                let (first, second) = chunk.as_slices();
                dst[..first.len()].copy_from_slice(first);
                dst[first.len()..first.len() + second.len()].copy_from_slice(second);
                chunk.commit_all();
                available
            }
            Err(_) => 0,
        }
    }

    /// Discard up to `count` oldest samples from the buffer without allocating.
    pub fn discard(&mut self, count: usize) -> usize {
        let to_drop = self.inner.slots().min(count);
        if to_drop == 0 {
            return 0;
        }
        match self.inner.read_chunk(to_drop) {
            Ok(chunk) => {
                chunk.commit_all();
                to_drop
            }
            Err(_) => 0,
        }
    }

    /// Drain all currently queued samples.
    pub fn clear(&mut self) -> usize {
        let all = self.inner.slots();
        self.discard(all)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_buffer_push_pop_and_wrap() {
        let (mut prod, mut cons) = audio_ring_buffer(8);
        assert_eq!(prod.capacity(), 8);
        assert_eq!(cons.filled_slots(), 0);

        let data1 = [1.0, 2.0, 3.0, 4.0, 5.0];
        assert_eq!(prod.push_slice(&data1), 5);
        assert_eq!(cons.filled_slots(), 5);

        let mut out = [0.0; 3];
        assert_eq!(cons.pop_slice(&mut out), 3);
        assert_eq!(out, [1.0, 2.0, 3.0]);

        // Wrap around write
        let data2 = [6.0, 7.0, 8.0, 9.0, 10.0, 11.0];
        assert_eq!(prod.push_slice(&data2), 6);
        assert_eq!(cons.filled_slots(), 8);

        let mut all = [0.0; 8];
        assert_eq!(cons.pop_slice(&mut all), 8);
        assert_eq!(all, [4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 11.0]);
    }

    #[test]
    fn ring_buffer_discard_and_clear() {
        let (mut prod, mut cons) = audio_ring_buffer(16);
        let data = [0.25; 10];
        assert!(prod.push_all_or_drop(&data));
        assert_eq!(cons.discard(4), 4);
        assert_eq!(cons.filled_slots(), 6);
        assert_eq!(cons.clear(), 6);
        assert_eq!(cons.filled_slots(), 0);
    }
}
