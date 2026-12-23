// Symphonia
// Copyright (c) 2019-2022 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use symphonia_core::errors::{decode_error, Result};
use symphonia_core::io::ReadBytes;

use crate::atoms::{Atom, AtomHeader};

#[derive(Debug)]
pub struct SampleDurationEntry {
    pub sample_count: u32,
    pub sample_delta: u32,
}

/// Time-to-sample atom.
#[allow(dead_code)]
#[derive(Debug)]
pub struct SttsAtom {
    /// Atom header.
    header: AtomHeader,
    pub entries: Vec<SampleDurationEntry>,
    pub total_duration: u64,
    pub total_samples: u32,
    starts: Vec<(u32, u64)>,
}

impl SttsAtom {
    /// Get the timestamp and duration for the sample indicated by `sample_num`. Note, `sample_num`
    /// is indexed relative to the `SttsAtom`. Complexity of this function in O(N).
    pub fn find_timing_for_sample(&self, sample_num: u32) -> Option<(u64, u32)> {
        let index = self.starts.partition_point(|&(start, _)| start <= sample_num).checked_sub(1)?;
        let (start, ts) = self.starts[index];
        let entry = self.entries.get(index)?;
        if sample_num.checked_sub(start)? >= entry.sample_count { return None; }
        Some((ts + u64::from(sample_num - start) * u64::from(entry.sample_delta), entry.sample_delta))
    }

    /// Get the sample that contains the timestamp indicated by `ts`. Note, the returned `sample_num`
    /// is indexed relative to the `SttsAtom`. Complexity of this function in O(N).
    pub fn find_sample_for_timestamp(&self, ts: u64) -> Option<u32> {
        let mut ts_accum = 0;
        let mut sample_num = 0;

        for entry in &self.entries {
            let delta = u64::from(entry.sample_delta) * u64::from(entry.sample_count);

            if ts_accum + delta > ts {
                sample_num += ((ts - ts_accum) / u64::from(entry.sample_delta)) as u32;
                return Some(sample_num);
            }

            ts_accum += delta;
            sample_num += entry.sample_count;
        }

        None
    }
}

impl Atom for SttsAtom {
    fn header(&self) -> AtomHeader {
        self.header
    }

    fn read<B: ReadBytes>(reader: &mut B, header: AtomHeader) -> Result<Self> {
        let (_, _) = AtomHeader::read_extra(reader)?;

        let entry_count = reader.read_be_u32()?;

        let mut total_duration: u64 = 0;
        let mut total_samples: u32 = 0;
        let mut starts = Vec::new();

        // TODO: Limit table length.
        if entry_count > 1_000_000 || u64::from(entry_count) * 8 > header.data_len.saturating_sub(8) {
            return decode_error("isomp4: invalid table length");
        }
        let mut entries = Vec::with_capacity(entry_count as usize);

        for _ in 0..entry_count {
            let sample_count = reader.read_be_u32()?;
            let sample_delta = reader.read_be_u32()?;

            if sample_count == 0 || sample_delta == 0 { return decode_error("isomp4: invalid sample timing"); }
            starts.push((total_samples, total_duration));
            total_samples = total_samples.checked_add(sample_count).ok_or(symphonia_core::errors::Error::DecodeError("isomp4: sample count overflow"))?;
            total_duration = total_duration.checked_add(u64::from(sample_count) * u64::from(sample_delta)).ok_or(symphonia_core::errors::Error::DecodeError("isomp4: duration overflow"))?;

            entries.push(SampleDurationEntry { sample_count, sample_delta });
        }

        Ok(SttsAtom { header, entries, total_duration, total_samples, starts })
    }
}
