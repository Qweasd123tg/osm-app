//! Host-side benchmark of the production index, excluding compilation and IPC.
use serde_json::{json, Value};
use sloi_layers::stops::StopIndex;
use std::error::Error;
use std::fs;
use std::hint::black_box;
use std::io;
use std::path::PathBuf;
use std::time::Instant;

type Query = (f64, [f64; 4]);

fn prepare(catalogue: &[u8]) -> Result<StopIndex, &'static str> {
    let index = StopIndex::from_bytes(black_box(catalogue))?;
    // In the JS implementation the first query initializes the spatial index.
    // An empty point on the coverage boundary exercises that same step.
    black_box(index.query(16.0, [29.0, 59.0, 29.0, 59.0]));
    Ok(index)
}

fn batch(index: &StopIndex, queries: &[Query], repetitions: usize) -> usize {
    let mut total = 0;
    for _ in 0..repetitions {
        for &(zoom, bounds) in queries {
            let bytes = index.query(black_box(zoom), black_box(bounds));
            total += black_box(bytes).len();
        }
    }
    black_box(total)
}

fn main() -> Result<(), Box<dyn Error>> {
    let catalogue = std::env::args_os()
        .nth(1)
        .map(PathBuf::from)
        .ok_or("missing stop catalogue path")?;
    let catalogue = fs::read(catalogue)?;
    let (queries, samples, repetitions): (Vec<Query>, usize, usize) =
        serde_json::from_reader(io::stdin().lock())?;
    assert!(!queries.is_empty() && samples > 0 && repetitions > 0);

    for _ in 0..3 {
        black_box(prepare(&catalogue)?);
    }
    let mut prep_ms = Vec::with_capacity(samples);
    for _ in 0..samples {
        let start = Instant::now();
        let index = black_box(prepare(&catalogue)?);
        prep_ms.push(start.elapsed().as_secs_f64() * 1000.0);
        drop(index);
    }
    let index = prepare(&catalogue)?;
    for _ in 0..5 {
        batch(&index, &queries, repetitions);
    }
    let mut batch_ms = Vec::with_capacity(samples);
    let mut total_bytes = 0;
    for _ in 0..samples {
        let start = Instant::now();
        total_bytes = batch(&index, &queries, repetitions);
        batch_ms.push(start.elapsed().as_secs_f64() * 1000.0);
    }
    // Retain the untimed semantic results to verify the exact benchmark input.
    let answers: Vec<Value> = queries
        .iter()
        .map(|&(zoom, bounds)| serde_json::from_slice(&index.query(zoom, bounds)))
        .collect::<Result<_, _>>()?;
    serde_json::to_writer(
        io::stdout().lock(),
        &json!({
            "prepMs": prep_ms,
            "batchMs": batch_ms,
            "totalBytes": total_bytes,
            "answers": answers,
        }),
    )?;
    Ok(())
}
