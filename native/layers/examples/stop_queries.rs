//! Query the production index from a host-side parity test.
use sloi_layers::stops::StopIndex;
use std::error::Error;
use std::fs;
use std::io::{self, Write};
use std::path::PathBuf;

fn main() -> Result<(), Box<dyn Error>> {
    let catalogue = std::env::args_os()
        .nth(1)
        .map(PathBuf::from)
        .ok_or("missing stop catalogue path")?;
    let index = StopIndex::from_bytes(&fs::read(catalogue)?)?;
    let queries: Vec<(f64, [f64; 4])> = serde_json::from_reader(io::stdin().lock())?;
    let mut output = io::BufWriter::new(io::stdout().lock());
    for (zoom, bounds) in queries {
        output.write_all(&index.query(zoom, bounds))?;
        output.write_all(b"\n")?;
    }
    output.flush()?;
    Ok(())
}
