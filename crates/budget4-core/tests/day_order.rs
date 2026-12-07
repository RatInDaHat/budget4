//! Same-day transactions: inflows come first by default, a hand-set order overrides that, the
//! order syncs to other devices, and it's dropped when a transaction moves to another day.

use budget4_core::budget::register_rows;
use budget4_core::create::create_budget;
use budget4_core::editor::{AccountInput, Editor, TransactionInput};
use budget4_core::json::ObjExt;
use budget4_core::package::{BudgetPackage, OpenOptions};
use budget4_core::store::Store;

fn opts() -> OpenOptions {
    OpenOptions { backup_on_first_save: false, ..OpenOptions::new("Laptop", "test") }
}

fn txn(account: &str, date: &str, amount: f64) -> TransactionInput {
    TransactionInput { account_id: account.into(), date: date.into(), amount, ..Default::default() }
}

/// (amount, running balance) for one day, in register order.
fn day(store: &Store, account: &str, date: &str) -> Vec<(f64, f64)> {
    register_rows(store, Some(account), 2).into_iter().filter(|(t, _)| t.str_of("date") == Some(date)).map(|(t, rb)| (t.f("amount"), rb)).collect()
}

#[test]
fn same_day_order() {
    let dir = tempfile::tempdir().unwrap();
    let mut pkg = create_budget(dir.path(), "Order", "en_US", opts()).unwrap();
    let mut ed = Editor::new(&mut pkg.store, 2);
    let input = AccountInput {
        name: "Checking".into(),
        account_type: "Checking".into(),
        on_budget: true,
        starting_balance: 1000.0,
        starting_date: Some("2026-10-01".into()),
        note: None,
    };
    let acct = ed.create_account(&input).unwrap();
    let a = ed.save_transaction(&txn(&acct, "2026-10-05", -40.0)).unwrap();
    let b = ed.save_transaction(&txn(&acct, "2026-10-05", 100.0)).unwrap();
    let c = ed.save_transaction(&txn(&acct, "2026-10-05", -10.0)).unwrap();

    // Default: the deposit first.
    assert_eq!(day(&pkg.store, &acct, "2026-10-05")[0], (100.0, 1100.0));

    // By hand: a, then b; c (not named) keeps its place after them.
    Editor::new(&mut pkg.store, 2).reorder_day(&acct, &[a.clone(), b.clone()]).unwrap();
    assert_eq!(day(&pkg.store, &acct, "2026-10-05"), vec![(-40.0, 960.0), (100.0, 1060.0), (-10.0, 1050.0)]);

    // A new transaction on that day goes after the hand-ordered ones.
    let d = Editor::new(&mut pkg.store, 2).save_transaction(&txn(&acct, "2026-10-05", 5.0)).unwrap();
    assert_eq!(day(&pkg.store, &acct, "2026-10-05").last(), Some(&(5.0, 1055.0)));

    // Other days and accounts can't be mixed in.
    let other = Editor::new(&mut pkg.store, 2).save_transaction(&txn(&acct, "2026-10-06", -1.0)).unwrap();
    assert!(Editor::new(&mut pkg.store, 2).reorder_day(&acct, &[a.clone(), other.clone()]).is_err());

    // The order reaches another device.
    pkg.publish().unwrap();
    let mut second = BudgetPackage::open(&pkg.folder, opts()).unwrap();
    second.sync().unwrap();
    assert_eq!(day(&second.store, &acct, "2026-10-05"), day(&pkg.store, &acct, "2026-10-05"));

    // Moving a transaction to another day drops its order there.
    let mut moved = txn(&acct, "2026-10-06", -40.0);
    moved.id = Some(a.clone());
    Editor::new(&mut pkg.store, 2).save_transaction(&moved).unwrap();
    assert!(pkg.store.get(&a).unwrap().get(budget4_core::budget::DAY_ORDER).is_none_or(|v| v.is_null()));
    let _ = (c, d);
}
