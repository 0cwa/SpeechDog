// Symphonia
// Copyright (c) 2019-2022 The Project Symphonia Developers.
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use symphonia_core::errors::{decode_error, Result};
use symphonia_core::io::ReadBytes;

use crate::atoms::{stsc::StscEntry, stsz::SampleSize};
use crate::atoms::{Atom, AtomHeader, AtomIterator, AtomType};
use crate::atoms::{Co64Atom, StcoAtom, StscAtom, StsdAtom, StszAtom, SttsAtom};

use log::warn;

/// Sample table atom.
#[allow(dead_code)]
#[derive(Debug)]
pub struct StblAtom {
    /// Atom header.
    header: AtomHeader,
    pub stsd: StsdAtom,
    pub stts: SttsAtom,
    pub stsc: StscAtom,
    pub stsz: StszAtom,
    pub stco: Option<StcoAtom>,
    pub co64: Option<Co64Atom>,
}

impl Atom for StblAtom {
    fn header(&self) -> AtomHeader {
        self.header
    }

    fn read<B: ReadBytes>(reader: &mut B, header: AtomHeader) -> Result<Self> {
        let mut iter = AtomIterator::new(reader, header);

        let mut stsd = None;
        let mut stts = None;
        let mut stsc = None;
        let mut stsz = None;
        let mut stco = None;
        let mut co64 = None;

        while let Some(header) = iter.next()? {
            match header.atype {
                AtomType::SampleDescription => {
                    stsd = Some(iter.read_atom::<StsdAtom>()?);
                }
                AtomType::TimeToSample => {
                    stts = Some(iter.read_atom::<SttsAtom>()?);
                }
                AtomType::CompositionTimeToSample => {
                    return decode_error("isomp4: composition offsets are unsupported");
                }
                AtomType::SyncSample => {
                    // Sync sample atom is only required for video.
                    warn!("ignoring stss atom.");
                }
                AtomType::SampleToChunk => {
                    stsc = Some(iter.read_atom::<StscAtom>()?);
                }
                AtomType::SampleSize => {
                    stsz = Some(iter.read_atom::<StszAtom>()?);
                }
                AtomType::ChunkOffset | AtomType::ChunkOffset64 if stco.is_some() || co64.is_some() => {
                    return decode_error("isomp4: duplicate chunk offset table");
                }
                AtomType::ChunkOffset => {
                    stco = Some(iter.read_atom::<StcoAtom>()?);
                }
                AtomType::ChunkOffset64 => {
                    co64 = Some(iter.read_atom::<Co64Atom>()?);
                }
                _ => (),
            }
        }

        if stsd.is_none() {
            return decode_error("isomp4: missing stsd atom");
        }

        if stts.is_none() {
            return decode_error("isomp4: missing stts atom");
        }

        if stsc.is_none() {
            return decode_error("isomp4: missing stsc atom");
        }

        if stsz.is_none() {
            return decode_error("isomp4: missing stsz atom");
        }

        if stts.as_ref().unwrap().total_samples != stsz.as_ref().unwrap().sample_count {
            return decode_error("isomp4: timing and size sample counts differ");
        }
        Ok(StblAtom {
            header,
            stsd: stsd.unwrap(),
            stts: stts.unwrap(),
            stsc: stsc.unwrap(),
            stsz: stsz.unwrap(),
            stco,
            co64,
        })
    }
}

impl StblAtom {
    pub(crate) fn validate_media_ranges(&self, media: &[(u64, u64)]) -> Result<()> {
        let groups = &self.stsc.entries;
        let count = self.stsz.sample_count;
        let sizes = &self.stsz.sample_sizes;
        match (&self.stco, &self.co64) {
            (Some(table), None) => validate_chunks(&table.chunk_offsets, groups, count, sizes, media),
            (None, Some(table)) => validate_chunks(&table.chunk_offsets, groups, count, sizes, media),
            (None, None) if count == 0 && groups.is_empty() => Ok(()),
            _ => decode_error("isomp4: expected one chunk offset table"),
        }
    }
}

// Validate every track before packet reads. File order can differ from playback order.
fn validate_chunks<T: Copy + Into<u64>>(
    offsets: &[T],
    groups: &[StscEntry],
    count: u32,
    sizes: &SampleSize,
    media: &[(u64, u64)],
) -> Result<()> {
    let mut ranges = Vec::with_capacity(offsets.len());
    let mut sample = 0u32;
    let mut groups = groups.iter().peekable();
    let mut per_chunk = 0;
    for (index, &offset) in offsets.iter().enumerate() {
        if let Some(group) = groups.next_if(|g| g.first_chunk as usize == index) {
            per_chunk = group.samples_per_chunk;
        }
        if per_chunk == 0 || per_chunk > count - sample {
            return decode_error("isomp4: inconsistent chunk sample count");
        }
        let next = sample + per_chunk;
        // The size table has exactly count entries, each at most 32 MiB.
        let bytes = match sizes {
            SampleSize::Constant(size) => u64::from(*size) * u64::from(per_chunk),
            SampleSize::Variable(entries) => entries[sample as usize..next as usize]
                .iter().map(|&size| u64::from(size)).sum(),
        };
        let start = offset.into();
        let end = start.checked_add(bytes).ok_or(
            symphonia_core::errors::Error::DecodeError("isomp4: chunk end overflow"),
        )?;
        if bytes != 0 {
            if !media.iter().any(|&(first, limit)| first <= start && end <= limit) {
                return decode_error("isomp4: chunk outside media data");
            }
            ranges.push((start, end));
        }
        sample = next;
    }
    if sample != count || groups.next().is_some() {
        return decode_error("isomp4: incomplete chunk mapping");
    }
    ranges.sort_unstable();
    if ranges.windows(2).any(|pair| pair[0].1 > pair[1].0) {
        return decode_error("isomp4: overlapping chunks");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_second_offset_table_before_reading_its_entries() {
        for tag in [b"stco", b"co64"] {
            let atom = [&16u32.to_be_bytes()[..], tag, &[0; 8]].concat();
            let data = atom.repeat(2);
            let mut reader = symphonia_core::io::BufReader::new(&data);
            let header = AtomHeader { atype: AtomType::SampleTable, atom_len: 40, data_len: 32 };
            assert!(StblAtom::read(&mut reader, header).is_err());
            assert_eq!(reader.pos(), 24);
        }
    }

    #[test]
    fn each_whole_chunk_must_fit_one_media_region() {
        let groups = [group(0, 0, 2)];
        let sizes = SampleSize::Constant(4);
        let media = [(10, 18), (26, 34)];
        assert!(validate_chunks(&[10u64, 26], &groups, 4, &sizes, &media).is_ok());
        assert!(validate_chunks(&[14u64, 26], &groups, 4, &sizes, &media).is_err());
        assert!(validate_chunks(&[10u64, 27], &groups, 4, &sizes, &media).is_err());
    }

    fn group(first_chunk: u32, first_sample: u32, samples_per_chunk: u32) -> StscEntry {
        StscEntry { first_chunk, first_sample, samples_per_chunk, sample_desc_index: 1 }
    }

    #[test]
    fn checks_byte_ranges_in_file_order_across_mapping_changes() {
        let groups = [group(0, 0, 2), group(1, 2, 1)];
        let sizes = SampleSize::Variable(vec![2, 3, 4, 1]);
        assert!(validate_chunks(&[14u32, 10, 19], &groups, 4, &sizes, &[(0, u64::MAX)]).is_ok());
        assert!(validate_chunks(&[14u32, 10, 18], &groups, 4, &sizes, &[(0, u64::MAX)]).is_err());
    }

    #[test]
    fn rejects_reused_missing_and_overflowing_chunks() {
        let groups = [group(0, 0, 1)];
        let sizes = SampleSize::Constant(4);
        assert!(validate_chunks(&[8u64, 8], &groups, 2, &sizes, &[(0, u64::MAX)]).is_err());
        assert!(validate_chunks(&[8u64], &groups, 2, &sizes, &[(0, u64::MAX)]).is_err());
        assert!(validate_chunks(&[u64::MAX], &groups, 1, &sizes, &[(0, u64::MAX)]).is_err());
    }
}
