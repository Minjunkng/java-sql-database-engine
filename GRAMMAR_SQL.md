# SQL grammar and semantic restrictions

Keywords are case insensitive, identifiers case sensitive ASCII letter or
underscore followed by letters, digits or underscore. INT is an optionally
signed decimal integer in [-2147483648,2147483647]. Strings are single quoted,
with `''` for an embedded quote. `--` comments end at newline. Whitespace and
comments separate tokens. Comparison tokens use maximal munch; no regexes.

```ebnf
file        = { ";" | statement [ ";" ] } ;
statement   = create | insert | query ;
create      = "CREATE", "TABLE", ident, "(", coldef, { ",", coldef }, ")" ;
coldef      = ident, ( "INT" | "VARCHAR", "(", integer, ")" ) ;
insert      = "INSERT", "INTO", ident, "VALUES", "(", literal,
              { ",", literal }, ")" ;
query       = block, { setop, block } ;
setop       = "UNION", [ "ALL" ] | "INTERSECT" | "EXCEPT" ;
block       = "(", query, ")" | select ;
select      = "SELECT", [ "DISTINCT" ], select_list,
              "FROM", from_list,
              [ "WHERE", condition ],
              [ "GROUP", "BY", col_list, [ "HAVING", condition ] ],
              [ "ORDER", "BY", sort_list ],
              [ "LIMIT", integer ] ;
select_list = "*" | select_item, { ",", select_item } ;
select_item = ( column | aggregate ), [ "AS", ident ] ;
aggregate   = agg_name, "(", ( column | "*" ), ")" ;
agg_name    = "COUNT" | "SUM" | "AVG" | "MIN" | "MAX" ;
from_list   = table_ref, { ",", table_ref | "JOIN", table_ref, "ON", condition } ;
table_ref   = ident, [ [ "AS" ], ident ]
            | "(", query, ")", "AS", ident ;
col_list    = column, { ",", column } ;
sort_list   = sort_item, { ",", sort_item } ;
sort_item   = column, [ "ASC" | "DESC" ] ;
condition   = disjunction ;
disjunction = conjunction, { "OR", conjunction } ;
conjunction = negation, { "AND", negation } ;
negation    = "NOT", negation | "(", condition, ")" | comparison ;
comparison  = operand, comparator, operand ;
operand     = column | literal | aggregate ;
comparator  = "=" | "<>" | "!=" | "<" | "<=" | ">" | ">=" ;
column      = ident, [ ".", ident ] ;
literal     = integer | string ;
```

Semicolons are required **between** adjacent statements; the final statement's
semicolon is optional for files/--query. Interactive shell input waits for a
final semicolon. Empty statements are accepted. The repetition in `file`
is implemented with that separator constraint, not by guessing statement ends.

| Family | Tightest to loosest | Associativity |
|---|---|---|
| Boolean | parenthesized comparison, NOT, AND, OR | NOT right; AND/OR left |
| Set | parenthesized query; UNION/UNION ALL/INTERSECT/EXCEPT at equal precedence | left |
| FROM | table reference; successive JOIN ON and comma steps | left |

Explicit differences/extensions from the sketch: bare base-table aliases are
accepted because the examples use them; comma and JOIN chains may mix;
`!=` is accepted along with `<>`; aggregates are parsed as condition operands
so WHERE can produce an **aggregate** error and HAVING can use aggregate calls.
The semantic pass permits aggregate condition operands only in HAVING, replacing
them with group output names. HAVING without GROUP BY is outside this subset.
Only COUNT accepts *. SUM/AVG require INT. ORDER BY takes columns/aliases, not
arbitrary expressions. No NULL, arithmetic expressions, DISTINCT inside an
aggregate, outer joins, correlated subqueries, UPDATE, DELETE SQL, or implicit
casts between numeric and VARCHAR types are included.

Aggregate outputs may use internal BIGINT (SUM) and REAL (AVG); those are not
accepted in CREATE TABLE. SQL LIMIT must be nonnegative and VARCHAR length is
1..255 UTF-8 bytes. Errors retain lexical token positions through binding.
