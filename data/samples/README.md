# Sample statement files

All amounts are integer paise, currency INR, dates `yyyy-MM-dd`.
The demo (`demo/demo.sh`) generates dated copies of these files with
today's date, because reconciliation allows a +/- 2 day date tolerance.

| File | Expected outcome |
| --- | --- |
| `statement-clean.csv` | All 3 rows match PAY-001/002/003 exactly. 0 exceptions (if those are the only captured payments). |
| `statement-mismatch.csv` | PAY-002 is 1 paise short -> AMOUNT_MISMATCH exception. PAY-999 has no internal payment -> UNMATCHED_EXTERNAL exception. |
| `statement-malformed.csv` | Rejected entirely: line 2 amount is not integer paise, line 3 date is not yyyy-MM-dd, and STMT-2026-001 is duplicated. Nothing is imported. |
