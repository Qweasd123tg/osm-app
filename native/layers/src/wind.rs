//! Mobile finite-volume pressure projection. Matches NativeOutdoorWindPressure's
//! weighted eight-layer model, boundary conditions, PCG budget and convergence
//! criterion. Zero-weight ghost faces eliminate branches from the stencil;
//! the empirical wake and scene rasterization remain shared Java code.
pub const MAX_SIDE: usize = 256;
pub const MAX_LAYERS: usize = 16;
pub const MAX_CELLS: usize = MAX_SIDE * MAX_SIDE * 8;
const MIN_RESIDUAL: f64 = 0.0015;

// Android arm64 and x86_64 have NEON/SSE2 available as baseline features.
// Keep the exact scalar arithmetic order in four independent cells; other
// architectures use the portable loops. Cargo's size-optimized build can
// otherwise miss vectorization opportunities in the many-slice stencil.
#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
mod vectors {
    #[cfg(target_arch = "x86_64")]
    use std::arch::x86_64::{__m128 as V, _mm_loadu_ps as load4, _mm_storeu_ps as store4};
    #[cfg(target_arch = "x86_64")]
    pub(super) use std::arch::x86_64::{_mm_add_ps as add, _mm_mul_ps as mul, _mm_sub_ps as sub};

    #[cfg(target_arch = "aarch64")]
    use std::arch::aarch64::{float32x4_t as V, vld1q_f32 as load4, vst1q_f32 as store4};
    #[cfg(target_arch = "aarch64")]
    pub(super) use std::arch::aarch64::{vaddq_f32 as add, vmulq_f32 as mul, vsubq_f32 as sub};

    // Callers use i < len rounded down to a multiple of four on slices
    // constructed with identical lengths. Loads and stores are unaligned.
    #[inline(always)]
    pub(super) unsafe fn load(slice: &[f32], i: usize) -> V {
        load4(slice.as_ptr().add(i))
    }

    #[inline(always)]
    pub(super) unsafe fn store(slice: &mut [f32], i: usize, value: V) {
        store4(slice.as_mut_ptr().add(i), value)
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Quality {
    pub iterations: usize,
    pub initial_rms: f64,
    pub residual_rms: f64,
    pub max_ground_divergence: f64,
}

pub struct Ground {
    // Contiguous staggered face planes, bottom layer first.
    // East has (width+1)*height values per plane; south has width*(height+1).
    pub east: Vec<f32>,
    pub south: Vec<f32>,
    pub quality: Quality,
}

pub struct Input<'a> {
    pub width: usize,
    pub height: usize,
    pub cell: f64,
    pub levels: &'a [f64],
    pub speed: &'a [f32],
    pub mobility: &'a [f32],
    pub east: f64,
    pub south: f64,
    pub iterations: usize,
}

pub fn valid_shape(width: usize, height: usize, levels: usize) -> Option<usize> {
    let layers = levels.checked_sub(1)?;
    let length = width.checked_mul(height)?.checked_mul(layers)?;
    (width > 0
        && height > 0
        && width <= MAX_SIDE
        && height <= MAX_SIDE
        && layers > 0
        && layers <= MAX_LAYERS
        && length <= MAX_CELLS)
        .then_some(length)
}

impl Input<'_> {
    fn valid(&self) -> bool {
        let Some(n) = valid_shape(self.width, self.height, self.levels.len()) else {
            return false;
        };
        if self.speed.len() != n
            || self.mobility.len() != n
            || !(0.01..=10000.0).contains(&self.cell)
            || !(-2.0..=2.0).contains(&self.east)
            || !(-2.0..=2.0).contains(&self.south)
            || self.iterations > 128
            || self.levels[0] != 0.0
            || !self
                .levels
                .windows(2)
                .all(|p| (0.01..=512.0).contains(&(p[1] - p[0])))
        {
            return false;
        }
        self.speed.iter().zip(self.mobility).all(|(&s, &m)| {
            (0.0..=200.0).contains(&s) && (0.0..=4.0).contains(&m) && (s == 0.0 || m > 0.0)
        })
    }
}

struct Matrix {
    stride: usize,
    plane: usize,
    layers: usize,
    thickness: Vec<f32>,
    diagonal: Vec<f32>,
    inverse_pivot: Vec<f32>,
    east_weight: Vec<f32>,
    south_weight: Vec<f32>,
    upper_weight: Vec<f32>,
    volume: f64,
}

#[inline]
fn harmonic(a: f32, b: f32) -> f32 {
    2.0 * a * b / (a + b)
}

impl Matrix {
    fn new(input: &Input<'_>) -> Self {
        let stride = input.width + 2;
        let plane = stride * (input.height + 2);
        let layers = input.levels.len() - 1;
        let len = plane * (layers + 2);
        Self {
            stride,
            plane,
            layers,
            thickness: input
                .levels
                .windows(2)
                .map(|p| (p[1] - p[0]) as f32)
                .collect(),
            diagonal: vec![0.0; len],
            inverse_pivot: vec![0.0; len],
            east_weight: vec![0.0; len],
            south_weight: vec![0.0; len],
            upper_weight: vec![0.0; len],
            volume: 0.0,
        }
    }

    #[inline]
    fn range(&self) -> std::ops::Range<usize> {
        self.plane..self.plane * (self.layers + 1)
    }

    #[inline]
    fn index(&self, x: usize, y: usize, z: usize) -> usize {
        (z + 1) * self.plane + (y + 1) * self.stride + x + 1
    }

    fn assemble(
        &mut self,
        input: &Input<'_>,
        rhs: &mut [f32],
        residual: &mut [f32],
        cancelled: &mut impl FnMut() -> bool,
    ) -> bool {
        let w = input.width;
        let h = input.height;
        let size = w * h;
        let speed = input.speed;
        let mobility = input.mobility;
        let cell_squared = input.cell * input.cell;
        for z in 0..self.layers {
            if cancelled() {
                return false;
            }
            let dz = self.thickness[z];
            let up = if z + 1 < self.layers {
                (cell_squared / ((dz + self.thickness[z + 1]) as f64 * 0.5)) as f32
            } else {
                (cell_squared / (dz as f64 * 0.5)) as f32
            };
            for y in 0..h {
                for x in 0..w {
                    let raw = z * size + y * w + x;
                    let local = speed[raw];
                    if local == 0.0 {
                        continue;
                    }
                    let i = self.index(x, y, z);
                    let horizontal = dz * mobility[raw];
                    let mut diagonal = 0.0f32;
                    let mut left = 0.0f32;
                    let mut right = 0.0f32;
                    let mut north = 0.0f32;
                    let mut bottom = 0.0f32;

                    if x == 0 {
                        left = local;
                        diagonal += 2.0 * horizontal;
                    } else if speed[raw - 1] != 0.0 {
                        left = (local + speed[raw - 1]) * 0.5;
                        diagonal += self.east_weight[i - 1];
                    }
                    if x + 1 == w {
                        right = local;
                        diagonal += 2.0 * horizontal;
                    } else if speed[raw + 1] != 0.0 {
                        right = (local + speed[raw + 1]) * 0.5;
                        let c = dz * harmonic(mobility[raw], mobility[raw + 1]);
                        self.east_weight[i] = c;
                        diagonal += c;
                    }
                    if y == 0 {
                        north = local;
                        diagonal += 2.0 * horizontal;
                    } else if speed[raw - w] != 0.0 {
                        north = (local + speed[raw - w]) * 0.5;
                        diagonal += self.south_weight[i - self.stride];
                    }
                    if y + 1 == h {
                        bottom = local;
                        diagonal += 2.0 * horizontal;
                    } else if speed[raw + w] != 0.0 {
                        bottom = (local + speed[raw + w]) * 0.5;
                        let c = dz * harmonic(mobility[raw], mobility[raw + w]);
                        self.south_weight[i] = c;
                        diagonal += c;
                    }
                    let lower = self.upper_weight[i - self.plane];
                    diagonal += lower;
                    if z + 1 == self.layers {
                        diagonal += up * mobility[raw];
                    } else if speed[raw + size] != 0.0 {
                        let c = up * harmonic(mobility[raw], mobility[raw + size]);
                        self.upper_weight[i] = c;
                        diagonal += c;
                    }
                    self.diagonal[i] = diagonal;
                    self.volume += dz as f64;
                    // Preserve the Java initial and reset RHS arithmetic
                    // (the original reset promotes face differences to f64).
                    residual[i] = (dz as f64
                        * (input.east * (left - right) as f64
                            + input.south * (north - bottom) as f64))
                        as f32;
                    rhs[i] = (dz as f64
                        * (input.east * (left as f64 - right as f64)
                            + input.south * (north as f64 - bottom as f64)))
                        as f32;

                    if diagonal > 0.0 {
                        let pivot = diagonal as f64 + dz as f64 * 0.001
                            - (lower as f64 * lower as f64)
                                * self.inverse_pivot[i - self.plane] as f64;
                        self.inverse_pivot[i] = (1.0 / pivot.max(dz as f64 * 0.0001)) as f32;
                    }
                }
            }
        }
        true
    }

    /// Every solid/boundary face has a zero weight to its ghost neighbour.
    /// Contiguous, equally sized slices expose the seven-point stencil to
    /// the four-wide kernel without per-neighbour validity branches.
    fn apply(&self, x: &[f32], output: &mut [f32]) {
        let start = self.plane;
        let end = self.plane * (self.layers + 1);
        let center = &x[start..end];
        let left = &x[start - 1..end - 1];
        let right = &x[start + 1..end + 1];
        let north = &x[start - self.stride..end - self.stride];
        let south = &x[start + self.stride..end + self.stride];
        let lower = &x[..end - self.plane];
        let upper = &x[start + self.plane..end + self.plane];
        let diagonal = &self.diagonal[start..end];
        let wl = &self.east_weight[start - 1..end - 1];
        let wr = &self.east_weight[start..end];
        let wn = &self.south_weight[start - self.stride..end - self.stride];
        let ws = &self.south_weight[start..end];
        let wb = &self.upper_weight[..end - self.plane];
        let wt = &self.upper_weight[start..end];
        let output = &mut output[start..end];
        #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
        let tail = {
            use vectors::*;
            let n = output.len() & !3;
            // SAFETY: each read slice and output has exactly end-start elements.
            unsafe {
                for i in (0..n).step_by(4) {
                    let mut value = mul(load(diagonal, i), load(center, i));
                    value = sub(value, mul(load(wl, i), load(left, i)));
                    value = sub(value, mul(load(wr, i), load(right, i)));
                    value = sub(value, mul(load(wn, i), load(north, i)));
                    value = sub(value, mul(load(ws, i), load(south, i)));
                    value = sub(value, mul(load(wb, i), load(lower, i)));
                    value = sub(value, mul(load(wt, i), load(upper, i)));
                    store(output, i, value);
                }
            }
            n
        };
        #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
        let tail = 0;
        for (i, out) in output.iter_mut().enumerate().skip(tail) {
            *out = diagonal[i] * center[i]
                - wl[i] * left[i]
                - wr[i] * right[i]
                - wn[i] * north[i]
                - ws[i] * south[i]
                - wb[i] * lower[i]
                - wt[i] * upper[i];
        }
    }

    /// Tridiagonal block-Jacobi preconditioner for the stiff vertical columns.
    fn precondition(&self, r: &[f32], output: &mut [f32]) {
        for z in 1..=self.layers {
            let start = z * self.plane;
            let end = start + self.plane;
            let (past, tail) = output.split_at_mut(start);
            let previous = &past[start - self.plane..start];
            let weights = &self.upper_weight[start - self.plane..start];
            let pivot = &self.inverse_pivot[start..end];
            let source = &r[start..end];
            let output = &mut tail[..self.plane];
            #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
            let tail = {
                use vectors::*;
                let n = output.len() & !3;
                // SAFETY: all slices have exactly one plane of elements.
                unsafe {
                    for i in (0..n).step_by(4) {
                        let value = mul(
                            load(pivot, i),
                            add(load(source, i), mul(load(weights, i), load(previous, i))),
                        );
                        store(output, i, value);
                    }
                }
                n
            };
            #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
            let tail = 0;
            for (i, out) in output.iter_mut().enumerate().skip(tail) {
                *out = pivot[i] * (source[i] + weights[i] * previous[i]);
            }
        }
        for z in (1..self.layers).rev() {
            let start = z * self.plane;
            let end = start + self.plane;
            let (head, tail) = output.split_at_mut(end);
            let next = &tail[..self.plane];
            let weights = &self.upper_weight[start..end];
            let pivot = &self.inverse_pivot[start..end];
            let output = &mut head[start..end];
            #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
            let tail = {
                use vectors::*;
                let n = output.len() & !3;
                // SAFETY: all slices have exactly one plane of elements.
                unsafe {
                    for i in (0..n).step_by(4) {
                        let value = add(
                            load(output, i),
                            mul(mul(load(pivot, i), load(weights, i)), load(next, i)),
                        );
                        store(output, i, value);
                    }
                }
                n
            };
            #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
            let tail = 0;
            for (i, out) in output.iter_mut().enumerate().skip(tail) {
                *out += pivot[i] * weights[i] * next[i];
            }
        }
    }

    fn rms(&self, r: &[f32]) -> f64 {
        let sum = r[self.range()]
            .chunks_exact(self.plane)
            .zip(&self.thickness)
            .map(|(layer, dz)| {
                layer.iter().fold(0.0, |sum, &v| sum + v as f64 * v as f64) / *dz as f64
            })
            .sum::<f64>();
        (sum / self.volume.max(1.0)).sqrt()
    }

    fn reset(&self, rhs: &[f32], pressure: &[f32], product: &mut [f32], residual: &mut [f32]) {
        self.apply(pressure, product);
        for ((r, &b), &a) in residual[self.range()]
            .iter_mut()
            .zip(&rhs[self.range()])
            .zip(&product[self.range()])
        {
            *r = b - a;
        }
    }

    fn ground(
        &self,
        input: &Input<'_>,
        pressure: &[f32],
        iterations: usize,
        initial_rms: f64,
        residual_rms: f64,
        cancelled: &mut impl FnMut() -> bool,
    ) -> Option<Ground> {
        let w = input.width;
        let h = input.height;
        let size = w * h;
        let east_stride = (w + 1) * h;
        let south_stride = w * (h + 1);
        let mut east = vec![0.0; east_stride * self.layers];
        let mut south = vec![0.0; south_stride * self.layers];
        // All slices are reconstructed from the final shared pressure field.
        // Each face is written once; a solid boundary keeps its initialized zero.
        for (z, (east, south)) in east
            .chunks_exact_mut(east_stride)
            .zip(south.chunks_exact_mut(south_stride))
            .enumerate()
        {
            if cancelled() {
                return None;
            }
            let offset = z * size;
            let speed = &input.speed[offset..offset + size];
            let mobility = &input.mobility[offset..offset + size];
            let dz = self.thickness[z];
            for y in 0..h {
                for x in 0..w {
                    let p = y * w + x;
                    if speed[p] == 0.0 {
                        continue;
                    }
                    let i = self.index(x, y, z);
                    let e = y * (w + 1) + x;
                    if x == 0 {
                        east[e] = (speed[p] as f64 * input.east
                            - (2.0 * mobility[p] * pressure[i]) as f64)
                            as f32;
                    }
                    if x + 1 == w {
                        east[e + 1] = (speed[p] as f64 * input.east
                            + (2.0 * mobility[p] * pressure[i]) as f64)
                            as f32;
                    } else if speed[p + 1] != 0.0 {
                        east[e + 1] = (0.5 * (speed[p] + speed[p + 1]) as f64 * input.east
                            + (self.east_weight[i] / dz * (pressure[i] - pressure[i + 1])) as f64)
                            as f32;
                    }
                    if y == 0 {
                        south[p] = (speed[p] as f64 * input.south
                            - (2.0 * mobility[p] * pressure[i]) as f64)
                            as f32;
                    }
                    if y + 1 == h {
                        south[p + w] = (speed[p] as f64 * input.south
                            + (2.0 * mobility[p] * pressure[i]) as f64)
                            as f32;
                    } else if speed[p + w] != 0.0 {
                        south[p + w] = (0.5 * (speed[p] + speed[p + w]) as f64 * input.south
                            + (self.south_weight[i] / dz
                                * (pressure[i] - pressure[i + self.stride]))
                                as f64) as f32;
                    }
                }
            }
        }
        let speed = input.speed;
        let dz = self.thickness[0];
        let mut max_ground_divergence = 0.0f64;
        for y in 0..h {
            for x in 0..w {
                let p = y * w + x;
                if speed[p] == 0.0 {
                    continue;
                }
                let i = self.index(x, y, 0);
                let e = y * (w + 1) + x;
                let vertical = self.upper_weight[i] / dz * (pressure[i] - pressure[i + self.plane]);
                let divergence = east[e + 1] as f64 - east[e] as f64 + south[p + w] as f64
                    - south[p] as f64
                    + vertical as f64;
                max_ground_divergence = max_ground_divergence.max(divergence.abs());
            }
        }
        Some(Ground {
            east,
            south,
            quality: Quality {
                iterations,
                initial_rms,
                residual_rms,
                max_ground_divergence,
            },
        })
    }
}

fn dot(a: &[f32], b: &[f32]) -> f64 {
    a.iter()
        .zip(b)
        .fold(0.0, |sum, (&a, &b)| sum + a as f64 * b as f64)
}

/// Returns no field for malformed inputs, cancellation, or non-finite output.
/// The caller can retain its previous field or use the equivalent Java kernel
/// when native code is unavailable. All working buffers are local to the job.
pub fn solve(input: &Input<'_>, mut cancelled: impl FnMut() -> bool) -> Option<Ground> {
    if cancelled() || !input.valid() {
        return None;
    }
    let mut matrix = Matrix::new(input);
    let len = matrix.diagonal.len();
    let mut rhs = vec![0.0; len];
    let mut residual = vec![0.0; len];
    let mut pressure = vec![0.0; len];
    let mut direction = vec![0.0; len];
    let mut product = vec![0.0; len];
    if !matrix.assemble(input, &mut rhs, &mut residual, &mut cancelled) {
        return None;
    }
    let initial = matrix.rms(&residual);
    let mut error = initial;
    let cap = (input.iterations * 4).clamp(16, 128);
    let tolerance = (initial * 0.035).min(0.006).max(MIN_RESIDUAL);
    let mut step = 0;
    if error > tolerance {
        matrix.precondition(&residual, &mut direction);
        let range = matrix.range();
        let mut previous = dot(&residual[range.clone()], &direction[range.clone()]);
        while step < cap && error > tolerance {
            if cancelled() {
                return None;
            }
            if previous <= 1e-16 || !previous.is_finite() {
                break;
            }
            matrix.apply(&direction, &mut product);
            let denominator = dot(&direction[range.clone()], &product[range.clone()]);
            if denominator <= 1e-16 || !denominator.is_finite() {
                break;
            }
            let alpha = previous / denominator;
            // Combine the two PCG updates and residual norm in one pass.
            let mut sum = 0.0;
            let p = &mut pressure[range.clone()];
            let r = &mut residual[range.clone()];
            let d = &direction[range.clone()];
            let q = &product[range.clone()];
            for ((((p, r), d), q), &dz) in p
                .chunks_exact_mut(matrix.plane)
                .zip(r.chunks_exact_mut(matrix.plane))
                .zip(d.chunks_exact(matrix.plane))
                .zip(q.chunks_exact(matrix.plane))
                .zip(&matrix.thickness)
            {
                let mut layer = 0.0;
                for (((p, r), &d), &q) in p.iter_mut().zip(r).zip(d).zip(q) {
                    *p += (alpha * d as f64) as f32;
                    *r -= (alpha * q as f64) as f32;
                    layer += *r as f64 * *r as f64;
                }
                sum += layer / dz as f64;
            }
            error = (sum / matrix.volume.max(1.0)).sqrt();
            let restart = (step & 31) == 31 || error <= tolerance;
            step += 1;
            if restart {
                matrix.reset(&rhs, &pressure, &mut product, &mut residual);
                error = matrix.rms(&residual);
                if error <= tolerance {
                    break;
                }
                matrix.precondition(&residual, &mut direction);
                previous = dot(&residual[range.clone()], &direction[range.clone()]);
            } else {
                matrix.precondition(&residual, &mut product);
                let next = dot(&residual[range.clone()], &product[range.clone()]);
                let beta = next / previous;
                for (d, &p) in direction[range.clone()]
                    .iter_mut()
                    .zip(&product[range.clone()])
                {
                    *d = (p as f64 + beta * *d as f64) as f32;
                }
                previous = next;
            }
        }
    }
    if cancelled() {
        return None;
    }
    matrix.reset(&rhs, &pressure, &mut product, &mut residual);
    error = matrix.rms(&residual);
    let ground = matrix.ground(input, &pressure, step, initial, error, &mut cancelled)?;
    if !initial.is_finite()
        || !error.is_finite()
        || !ground.quality.max_ground_divergence.is_finite()
        || ground
            .east
            .iter()
            .chain(&ground.south)
            .any(|v| !v.is_finite())
        || cancelled()
    {
        None
    } else {
        Some(ground)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    const LEVELS: [f64; 9] = [0.0, 3.5, 7.0, 13.0, 21.0, 33.0, 51.0, 81.0, 125.0];

    fn fixture(w: usize, h: usize) -> (Vec<f32>, Vec<f32>) {
        let mut speed = vec![0.0; w * h * 8];
        let mut mobility = vec![0.0; speed.len()];
        for z in 0..8 {
            for y in 0..h {
                for x in 0..w {
                    let i = (z * h + y) * w + x;
                    let local = x >= 6 && x + 6 < w && y >= 6 && y + 6 < h;
                    let building = local && x % 10 >= 2 && x % 10 < 6 && y % 11 >= 2 && y % 11 < 7;
                    let roof = 1 + ((x / 10 * 3 + y / 11) % 6);
                    if building && z < roof {
                        continue;
                    }
                    let sheltered = local && x % 10 >= 6 && y % 11 >= 2 && y % 11 < 7;
                    let m = if sheltered && z < roof {
                        0.35 + 0.08 * z as f32
                    } else {
                        1.0
                    };
                    mobility[i] = m;
                    speed[i] = (1.0 + 0.25 * z as f32) * m;
                }
            }
        }
        (speed, mobility)
    }

    fn input<'a>(w: usize, h: usize, speed: &'a [f32], mobility: &'a [f32]) -> Input<'a> {
        Input {
            width: w,
            height: h,
            cell: 3.25,
            levels: &LEVELS,
            speed,
            mobility,
            east: 0.8,
            south: 0.6,
            iterations: 28,
        }
    }

    #[test]
    fn dense_projection_reduces_divergence_and_stays_impermeable() {
        let (w, h) = (96, 80);
        let (speed, mobility) = fixture(w, h);
        let field = solve(&input(w, h, &speed, &mobility), || false).unwrap();
        let q = field.quality;
        assert!(q.initial_rms > 0.05 && q.residual_rms < 0.008, "{q:?}");
        assert!(q.residual_rms < q.initial_rms * 0.05, "{q:?}");
        assert!(q.max_ground_divergence < 0.15, "{q:?}");
        assert_eq!(field.east.len(), 8 * (w + 1) * h);
        assert_eq!(field.south.len(), 8 * w * (h + 1));
        for z in 0..8 {
            let east_start = z * (w + 1) * h;
            let south_start = z * w * (h + 1);
            for y in 0..h {
                for x in 0..w {
                    if speed[(z * h + y) * w + x] != 0.0 {
                        continue;
                    }
                    assert_eq!(field.east[east_start + y * (w + 1) + x], 0.0);
                    assert_eq!(field.east[east_start + y * (w + 1) + x + 1], 0.0);
                    assert_eq!(field.south[south_start + y * w + x], 0.0);
                    assert_eq!(field.south[south_start + (y + 1) * w + x], 0.0);
                }
            }
        }
    }

    #[test]
    fn matches_java_pressure_on_the_same_nonuniform_fixture() {
        // Values from NativeOutdoorWindPressure on OpenJDK with this exact
        // speed/mobility array. Full-array comparison also runs on Android.
        let (w, h) = (96, 80);
        let (speed, mobility) = fixture(w, h);
        let field = solve(&input(w, h, &speed, &mobility), || false).unwrap();
        let q = field.quality;
        assert_eq!(q.iterations, 32);
        assert!((q.initial_rms - 0.15917978641103764).abs() < 1e-7, "{q:?}");
        assert!(
            (q.residual_rms - 0.005486295095820164).abs() < 1e-5,
            "{q:?}"
        );
        assert!(
            (q.max_ground_divergence - 0.04566582478582859).abs() < 1e-4,
            "{q:?}"
        );
        let east = [
            (0, 0.79290515),
            (1, 0.7978605),
            (14, 0.8010144),
            (80, 0.8099744),
            (522, 1.0118048),
            (1248, 0.8127113),
            (2485, 0.22137778),
            (4008, 0.64812654),
            (5994, 0.12329956),
            (7759, 0.7849685),
        ];
        let south = [
            (0, 0.5929051),
            (1, 0.58862615),
            (239, 0.46981353),
            (784, 0.34955817),
            (1530, 0.7394503),
            (2485, 0.0),
            (3997, 0.6757094),
            (5121, 0.26062974),
            (7498, 0.5831143),
            (7775, 0.5849685),
        ];
        for (i, expected) in east {
            assert!(
                (field.east[i] - expected).abs() < 1e-4,
                "east {i}: {}",
                field.east[i]
            );
        }
        for (i, expected) in south {
            assert!(
                (field.south[i] - expected).abs() < 1e-4,
                "south {i}: {}",
                field.south[i]
            );
        }
    }

    #[test]
    fn uniform_field_keeps_incident_direction_even_at_edges() {
        let (w, h) = (12, 16);
        let speed = vec![1.0; w * h * 8];
        let mobility = vec![1.0; speed.len()];
        let field = solve(&input(w, h, &speed, &mobility), || false).unwrap();
        assert_eq!(field.quality.iterations, 0);
        assert!(field.east.iter().all(|&v| v == 0.8f32));
        assert!(field.south.iter().all(|&v| v == 0.6f32));
    }

    #[test]
    fn uniform_horizontal_layers_keep_their_own_normalized_speed() {
        let (w, h) = (23, 17);
        let size = w * h;
        let mut speed = vec![0.0; size * 8];
        let mobility = vec![1.0; speed.len()];
        for (level, layer) in speed.chunks_exact_mut(size).enumerate() {
            let center = (LEVELS[level] + LEVELS[level + 1]) * 0.5;
            let ambient = (center / 0.5).ln_1p() / (1.75f64 / 0.5).ln_1p();
            layer.fill(ambient as f32);
        }
        let field = solve(&input(w, h, &speed, &mobility), || false).unwrap();
        assert_eq!(field.quality.iterations, 0);
        for z in 0..8 {
            let expected_east = (0.8 * speed[z * size] as f64) as f32;
            let expected_south = (0.6 * speed[z * size] as f64) as f32;
            let east_start = z * (w + 1) * h;
            let south_start = z * w * (h + 1);
            assert!(field.east[east_start..east_start + (w + 1) * h]
                .iter()
                .all(|&v| v == expected_east));
            assert!(field.south[south_start..south_start + w * (h + 1)]
                .iter()
                .all(|&v| v == expected_south));
        }
    }

    #[test]
    fn invalid_parameters_and_cancelled_jobs_return_no_field() {
        let (w, h) = (72, 72);
        let (mut speed, mobility) = fixture(w, h);
        let mut probe = 0;
        assert!(solve(&input(w, h, &speed, &mobility), || {
            probe += 1;
            probe > 12
        })
        .is_none());
        assert!(probe > 12);
        speed[23] = f32::NAN;
        assert!(solve(&input(w, h, &speed, &mobility), || false).is_none());
        assert!(valid_shape(usize::MAX, h, 9).is_none());
        assert!(valid_shape(MAX_SIDE, MAX_SIDE, MAX_LAYERS + 1).is_none());
    }

    #[test]
    #[ignore = "manual warmed release-mode timing, no hardware threshold"]
    fn pressure_benchmark() {
        for cells in [128, 180, 192] {
            let (speed, mobility) = fixture(cells, cells);
            let input = input(cells, cells, &speed, &mobility);
            for _ in 0..4 {
                let now = Instant::now();
                let field = solve(&input, || false).unwrap();
                println!("{cells}x{cells}x8 {:?} {:?}", now.elapsed(), field.quality);
                std::hint::black_box(field);
            }
        }
    }
}
