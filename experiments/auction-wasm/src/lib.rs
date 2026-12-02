//! Exact, bounded, single-instrument limit-order auction decision kernel.
//!
//! Prices are unsigned integers in units of 10^-30, strictly between 0 and
//! 1000. A price is passed as `(high_64_bits, low_64_bits)`; reference `(0, 0)`
//! means no reference. Side 0 is buy and side 1 is sell. At most 64 orders are
//! admitted, each with quantity 1..=1_000_000. Thus either side's total is at
//! most 64_000_000 and every exported quantity fits u32 exactly.
//!
//! State belongs to the calling thread (one state in an ordinary Wasm instance).
//! `reset` clears orders and results. Every `add_order` or `evaluate` attempt
//! clears previous result rows and winner first. A failed add does not change
//! admitted orders. Until a successful evaluate, reason is -1 and winner is -1;
//! reset itself exposes the empty-book reason 0. Invalid row indices return 0,
//! which cannot be a valid price. Callers must use evaluate's returned row count
//! rather than infer row presence from a quantity that can legitimately be 0.
//!
//! Evaluation reports eligible quantities at each ascending numeric limit
//! price, and ranks candidates by matched volume, absolute imbalance, optional
//! reference distance, then higher price. It does not execute trades or track
//! clients, positions, reservations, or trading phases.

use std::cell::RefCell;
use std::cmp::Ordering;

const MAX_ORDERS: usize = 64;
const MAX_QUANTITY: u32 = 1_000_000;
const SCALE: u128 = 10_u128.pow(30);
const PRICE_LIMIT: u128 = 1_000 * SCALE;

const INVALID: i32 = -1;
const NO_LIMIT_PRICE: i32 = 0;
const NO_CROSS: i32 = 1;
const ONLY_CANDIDATE: i32 = 2;
const MAX_VOLUME: i32 = 3;
const MIN_IMBALANCE: i32 = 4;
const NEAREST_REFERENCE: i32 = 5;
const HIGHEST_PRICE: i32 = 6;

#[derive(Clone, Copy)]
struct Order {
    price: u128,
    quantity: u32,
    buy: bool,
}

#[derive(Clone, Copy)]
struct Row {
    price: u128,
    buys: u32,
    sells: u32,
}

impl Row {
    fn matched(self) -> u32 {
        self.buys.min(self.sells)
    }

    fn imbalance(self) -> u32 {
        self.buys.abs_diff(self.sells)
    }
}

struct Kernel {
    orders: Vec<Order>,
    rows: Vec<Row>,
    winner: Option<usize>,
    reason: i32,
}

impl Kernel {
    const fn new() -> Self {
        Self {
            orders: Vec::new(),
            rows: Vec::new(),
            winner: None,
            reason: NO_LIMIT_PRICE,
        }
    }

    fn invalidate(&mut self) {
        self.rows.clear();
        self.winner = None;
        self.reason = INVALID;
    }

    fn add(&mut self, side: u32, price: u128, quantity: u32) -> i32 {
        self.invalidate();
        if side > 1
            || price == 0
            || price >= PRICE_LIMIT
            || quantity == 0
            || quantity > MAX_QUANTITY
            || self.orders.len() >= MAX_ORDERS
        {
            return INVALID;
        }
        self.orders.push(Order {
            price,
            quantity,
            buy: side == 0,
        });
        0
    }

    fn evaluate(&mut self, reference: u128) -> i32 {
        self.invalidate();
        if reference >= PRICE_LIMIT {
            return INVALID;
        }
        if self.orders.is_empty() {
            self.reason = NO_LIMIT_PRICE;
            return 0;
        }
        let reference = (reference != 0).then_some(reference);
        let mut sorted = self.orders.clone();
        sorted.sort_unstable_by_key(|order| order.price);
        let mut levels: Vec<Row> = Vec::with_capacity(sorted.len());
        let mut eligible_buys = 0;
        for order in sorted {
            let at_same_level = levels
                .last()
                .is_some_and(|level| level.price == order.price);
            if !at_same_level {
                levels.push(Row {
                    price: order.price,
                    buys: 0,
                    sells: 0,
                });
            }
            // Non-empty after the insertion above; these additions cannot
            // exceed MAX_ORDERS * MAX_QUANTITY under the admission checks.
            let level = levels.last_mut().expect("a price level was inserted");
            if order.buy {
                level.buys += order.quantity;
                eligible_buys += order.quantity;
            } else {
                level.sells += order.quantity;
            }
        }

        let mut eligible_sells = 0;
        let mut winner: Option<usize> = None;
        let mut runner_up: Option<usize> = None;
        for level in levels {
            eligible_sells += level.sells;
            let candidate = Row {
                price: level.price,
                buys: eligible_buys,
                sells: eligible_sells,
            };
            let index = self.rows.len();
            self.rows.push(candidate);
            match winner {
                None => winner = Some(index),
                Some(best)
                    if compare(candidate, self.rows[best], reference).0 == Ordering::Greater =>
                {
                    runner_up = winner;
                    winner = Some(index);
                }
                _ => match runner_up {
                    None => runner_up = Some(index),
                    Some(next)
                        if compare(candidate, self.rows[next], reference).0
                            == Ordering::Greater =>
                    {
                        runner_up = Some(index);
                    }
                    _ => {}
                },
            }
            // Equal-price buys qualify for this row, but not the next one.
            eligible_buys -= level.buys;
        }

        let best = winner.expect("a non-empty order book has a candidate");
        if self.rows[best].matched() == 0 {
            self.reason = NO_CROSS;
        } else {
            self.winner = Some(best);
            self.reason = runner_up.map_or(ONLY_CANDIDATE, |next| {
                compare(self.rows[best], self.rows[next], reference).1
            });
        }
        self.rows.len() as i32
    }
}

/// One comparison supplies both ordering and the first decisive rule.
fn compare(first: Row, second: Row, reference: Option<u128>) -> (Ordering, i32) {
    let volume = first.matched().cmp(&second.matched());
    if volume != Ordering::Equal {
        return (volume, MAX_VOLUME);
    }
    let imbalance = second.imbalance().cmp(&first.imbalance());
    if imbalance != Ordering::Equal {
        return (imbalance, MIN_IMBALANCE);
    }
    if let Some(reference) = reference {
        let distance = second
            .price
            .abs_diff(reference)
            .cmp(&first.price.abs_diff(reference));
        if distance != Ordering::Equal {
            return (distance, NEAREST_REFERENCE);
        }
    }
    (first.price.cmp(&second.price), HIGHEST_PRICE)
}

thread_local! {
    static KERNEL: RefCell<Kernel> = const { RefCell::new(Kernel::new()) };
}

fn combined(high: u64, low: u64) -> u128 {
    ((high as u128) << 64) | low as u128
}

#[no_mangle]
pub extern "C" fn reset() {
    KERNEL.with(|kernel| {
        let mut kernel = kernel.borrow_mut();
        kernel.orders.clear();
        kernel.invalidate();
        kernel.reason = NO_LIMIT_PRICE;
    });
}

#[no_mangle]
pub extern "C" fn add_order(side: u32, hi: u64, lo: u64, quantity: u32) -> i32 {
    KERNEL.with(|kernel| kernel.borrow_mut().add(side, combined(hi, lo), quantity))
}

#[no_mangle]
pub extern "C" fn evaluate(ref_hi: u64, ref_lo: u64) -> i32 {
    KERNEL.with(|kernel| kernel.borrow_mut().evaluate(combined(ref_hi, ref_lo)))
}

#[no_mangle]
pub extern "C" fn winner_index() -> i32 {
    KERNEL.with(|kernel| kernel.borrow().winner.map_or(INVALID, |index| index as i32))
}

#[no_mangle]
pub extern "C" fn reason_code() -> i32 {
    KERNEL.with(|kernel| kernel.borrow().reason)
}

#[no_mangle]
pub extern "C" fn price_hi(index: u32) -> u64 {
    KERNEL.with(|kernel| {
        kernel
            .borrow()
            .rows
            .get(index as usize)
            .map_or(0, |row| (row.price >> 64) as u64)
    })
}

#[no_mangle]
pub extern "C" fn price_lo(index: u32) -> u64 {
    KERNEL.with(|kernel| {
        kernel
            .borrow()
            .rows
            .get(index as usize)
            .map_or(0, |row| row.price as u64)
    })
}

#[no_mangle]
pub extern "C" fn buy_qty(index: u32) -> u32 {
    KERNEL.with(|kernel| {
        kernel
            .borrow()
            .rows
            .get(index as usize)
            .map_or(0, |row| row.buys)
    })
}

#[no_mangle]
pub extern "C" fn sell_qty(index: u32) -> u32 {
    KERNEL.with(|kernel| {
        kernel
            .borrow()
            .rows
            .get(index as usize)
            .map_or(0, |row| row.sells)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn add(side: u32, price: u128, quantity: u32) {
        assert_eq!(
            add_order(side, (price >> 64) as u64, price as u64, quantity),
            0
        );
    }

    fn eval(reference: u128) -> i32 {
        evaluate((reference >> 64) as u64, reference as u64)
    }

    fn row_price(index: u32) -> u128 {
        combined(price_hi(index), price_lo(index))
    }

    fn balanced_two_prices() {
        reset();
        for side in [0, 1] {
            add(side, 100 * SCALE, 1);
            add(side, 101 * SCALE, 1);
        }
    }

    #[test]
    fn empty_book_and_invalid_indices_are_explicit() {
        reset();
        assert_eq!(eval(0), 0);
        assert_eq!(winner_index(), -1);
        assert_eq!(reason_code(), NO_LIMIT_PRICE);
        for index in [0, 1, u32::MAX] {
            assert_eq!(price_hi(index), 0);
            assert_eq!(price_lo(index), 0);
            assert_eq!(buy_qty(index), 0);
            assert_eq!(sell_qty(index), 0);
        }
    }

    #[test]
    fn one_price_and_all_ranking_tie_breaks() {
        reset();
        add(0, 100 * SCALE, 3);
        add(1, 100 * SCALE, 2);
        assert_eq!(eval(0), 1);
        assert_eq!(winner_index(), 0);
        assert_eq!(reason_code(), ONLY_CANDIDATE);
        assert_eq!((buy_qty(0), sell_qty(0)), (3, 2));

        reset();
        for side in [0, 1] {
            for price in [100, 101, 102] {
                add(side, price * SCALE, 1);
            }
        }
        assert_eq!(eval(0), 3);
        assert_eq!(winner_index(), 1);
        assert_eq!(reason_code(), MAX_VOLUME);

        reset();
        add(0, 100 * SCALE, 1);
        add(0, 101 * SCALE, 1);
        add(1, 100 * SCALE, 1);
        assert_eq!(eval(0), 2);
        assert_eq!(winner_index(), 1);
        assert_eq!(reason_code(), MIN_IMBALANCE);

        balanced_two_prices();
        assert_eq!(eval(100 * SCALE), 2);
        assert_eq!(winner_index(), 0);
        assert_eq!(reason_code(), NEAREST_REFERENCE);
        assert_eq!(eval(100 * SCALE + SCALE / 2), 2);
        assert_eq!(winner_index(), 1);
        assert_eq!(reason_code(), HIGHEST_PRICE);
        assert_eq!(eval(0), 2);
        assert_eq!(winner_index(), 1);
        assert_eq!(reason_code(), HIGHEST_PRICE);
    }

    #[test]
    fn no_cross_keeps_curve_without_a_winner() {
        reset();
        add(0, 100 * SCALE, 2);
        add(1, 101 * SCALE, 3);
        assert_eq!(eval(0), 2);
        assert_eq!(winner_index(), -1);
        assert_eq!(reason_code(), NO_CROSS);
        assert_eq!((buy_qty(0), sell_qty(0)), (2, 0));
        assert_eq!((buy_qty(1), sell_qty(1)), (0, 3));
    }

    #[test]
    fn adjacent_fixed_point_units_choose_opposite_midpoint_sides() {
        reset();
        let ask = 31 * SCALE + 90 * SCALE / 100;
        let bid = 32 * SCALE + 40 * SCALE / 100;
        let midpoint = 32 * SCALE + 15 * SCALE / 100;
        add(1, ask, 200);
        add(0, bid, 200);
        assert_eq!(eval(midpoint - 1), 2);
        assert_eq!(row_price(winner_index() as u32), ask);
        assert_eq!(reason_code(), NEAREST_REFERENCE);
        assert_eq!(eval(midpoint + 1), 2);
        assert_eq!(row_price(winner_index() as u32), bid);
        assert_eq!(reason_code(), NEAREST_REFERENCE);
        assert_eq!(eval(midpoint), 2);
        assert_eq!(row_price(winner_index() as u32), bid);
        assert_eq!(reason_code(), HIGHEST_PRICE);
    }

    #[test]
    fn unsigned_limb_boundaries_round_trip_and_rows_stay_ascending() {
        reset();
        let prices = [
            (1_u128 << 64) + 1,
            (1_u128 << 63) + 1,
            (1_u128 << 64) - 1,
            (1_u128 << 63) - 1,
        ];
        for price in prices {
            add(0, price, 1);
            add(1, price, 1);
        }
        assert_eq!(eval(0), 4);
        let mut ascending = prices;
        ascending.sort_unstable();
        for (index, price) in ascending.iter().enumerate() {
            assert_eq!(row_price(index as u32), *price);
        }
    }

    #[test]
    fn invalid_mutations_and_references_invalidate_results_not_orders() {
        reset();
        add(0, 100 * SCALE, 1);
        assert_eq!(eval(0), 1);
        for (side, price, quantity) in [
            (2, 100 * SCALE, 1),
            (0, 0, 1),
            (0, PRICE_LIMIT, 1),
            (0, u128::MAX, 1),
            (0, 100 * SCALE, 0),
            (0, 100 * SCALE, MAX_QUANTITY + 1),
        ] {
            assert_eq!(
                add_order(side, (price >> 64) as u64, price as u64, quantity),
                INVALID
            );
            assert_eq!(winner_index(), -1);
            assert_eq!(reason_code(), INVALID);
            assert_eq!(row_price(0), 0);
            assert_eq!(eval(0), 1);
            assert_eq!(buy_qty(0), 1);
        }
        for invalid in [PRICE_LIMIT, u128::MAX] {
            assert_eq!(eval(invalid), INVALID);
            assert_eq!(winner_index(), -1);
            assert_eq!(reason_code(), INVALID);
            assert_eq!(row_price(0), 0);
            assert_eq!(eval(0), 1);
        }
        reset();
        add(0, PRICE_LIMIT - 1, 1);
        add(1, 1, 1);
        assert_eq!(eval(PRICE_LIMIT - 1), 2);
        assert_eq!(winner_index(), 1);
    }

    #[test]
    fn capacity_and_quantity_bounds_prevent_aggregate_overflow() {
        reset();
        for _ in 0..MAX_ORDERS {
            add(0, 100 * SCALE, MAX_QUANTITY);
        }
        assert_eq!(eval(0), 1);
        assert_eq!(buy_qty(0), 64_000_000);
        assert_eq!(reason_code(), NO_CROSS);
        assert_eq!(add_order(1, 0, 1, 1), INVALID);
        assert_eq!(reason_code(), INVALID);
        assert_eq!(eval(0), 1);
        assert_eq!(buy_qty(0), 64_000_000);
    }

    #[test]
    fn cumulative_rows_match_independent_eligible_quantity_sums() {
        reset();
        let mut state = 19_u64;
        let mut orders = Vec::new();
        for _ in 0..MAX_ORDERS {
            state = state
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1);
            let side = ((state >> 32) & 1) as u32;
            let price = 100 * SCALE + (state % 11) as u128 * SCALE / 100;
            let quantity = ((state >> 16) % 7 + 1) as u32;
            orders.push((side, price, quantity));
            add(side, price, quantity);
        }
        let count = eval(100 * SCALE + 5 * SCALE / 100);
        assert!(count > 0);
        let mut prices: Vec<_> = orders.iter().map(|(_, price, _)| *price).collect();
        prices.sort_unstable();
        prices.dedup();
        assert_eq!(count as usize, prices.len());
        for (index, price) in prices.into_iter().enumerate() {
            let buys: u32 = orders
                .iter()
                .filter(|(side, limit, _)| *side == 0 && *limit >= price)
                .map(|(_, _, quantity)| *quantity)
                .sum();
            let sells: u32 = orders
                .iter()
                .filter(|(side, limit, _)| *side == 1 && *limit <= price)
                .map(|(_, _, quantity)| *quantity)
                .sum();
            assert_eq!(row_price(index as u32), price);
            assert_eq!(
                (buy_qty(index as u32), sell_qty(index as u32)),
                (buys, sells)
            );
        }
    }
}
