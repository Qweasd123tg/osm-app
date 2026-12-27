//! A small WASM ABI. JavaScript owns the names and GeoJSON properties, and
//! reads the selected catalogue indices directly from linear memory.
use crate::stops::{Selection, SpatialIndex, MAX_STOPS};
use std::cell::RefCell;

struct State {
    input: Vec<f64>,
    index: Option<SpatialIndex>,
    scratch: Selection,
}

thread_local! {
    // WebAssembly instances have independent single-threaded state.
    static STATE: RefCell<State> = RefCell::new(State {
        input: Vec::new(),
        index: None,
        scratch: Selection::new(0),
    });
}

/// Reserve contiguous memory for lon, lat, caption group triples.
/// The pointer remains valid until another input call.
#[no_mangle]
pub extern "C" fn input(count: usize) -> *mut f64 {
    STATE.with(|state| {
        let mut state = state.borrow_mut();
        state.index = None;
        state.scratch = Selection::new(0);
        state.input.clear();
        if count == 0 || count > MAX_STOPS {
            return std::ptr::null_mut();
        }
        state.input.resize(3 * count, 0.0);
        state.input.as_mut_ptr()
    })
}

/// Validate the triples and construct the immutable catalogue index.
#[no_mangle]
pub extern "C" fn initialize() -> bool {
    STATE.with(|state| {
        let mut state = state.borrow_mut();
        let count = state.input.len() / 3;
        state.index = SpatialIndex::from_numbers(&state.input);
        state.scratch = Selection::new(if state.index.is_some() { count } else { 0 });
        state.index.is_some()
    })
}

/// Select a viewport, returning how many indices are available at result().
#[no_mangle]
pub extern "C" fn query(zoom: f64, west: f64, south: f64, east: f64, north: f64) -> usize {
    STATE.with(|state| {
        let mut state = state.borrow_mut();
        let State { index, scratch, .. } = &mut *state;
        match index {
            Some(index) => index
                .select(zoom, [west, south, east, north], scratch)
                .len(),
            None => 0,
        }
    })
}

/// The first query() returned number of uint32 indices. Valid until the next
/// call that modifies the state. JavaScript must read the result before querying.
#[no_mangle]
pub extern "C" fn result() -> *const u32 {
    STATE.with(|state| state.borrow().scratch.indices().as_ptr())
}
