import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/** Pure reusable Bonus 1 library layer. */
public class RAParser extends RALexer {
    public static Header parseHeader(String line, int lineNo) {
        List<Token> t = new Scanner(line, lineNo).scan();
        int i = 0;
        if (t.get(i).kind != TK.WORD)
            throw error("syntax error", "expected relation name in header", t.get(i).pos);
        String relationName = t.get(i++).text;
        if (t.get(i).kind != TK.LP)
            throw error("syntax error", "expected '(' in relation header", t.get(i).pos);
        i++;
        List<String> names = new ArrayList<>();
        if (t.get(i).kind != TK.WORD)
            throw error("syntax error", "expected attribute name in header", t.get(i).pos);
        names.add(t.get(i++).text);
        while (t.get(i).kind == TK.COMMA) {
            i++;
            if (t.get(i).kind != TK.WORD)
                throw error("syntax error", "expected attribute name in header", t.get(i).pos);
            names.add(t.get(i++).text);
        }
        TK[] expected = {TK.RP, TK.EQ, TK.LBRACE, TK.END};
        String[] descriptions = {"')'", "'='", "'{'", "end of header line"};
        for (int j = 0; j < expected.length; j++) {
            if (t.get(i).kind != expected[j])
                throw error("syntax error", "expected " + descriptions[j] + " in relation header", t.get(i).pos);
            i++;
        }
        for (int a = 0; a < names.size(); a++)
            for (int b = 0; b < a; b++)
                if (names.get(a).equals(names.get(b)))
                    throw error("schema error", "duplicate input attribute '" + names.get(a) + "'",
                                new Pos(lineNo, 1));
        return new Header(relationName, names);
    }
    public static Value[] parseTupleLine(String line, int lineNo) {
        List<Value> values = new ArrayList<>();
        int i = 0;
        while (true) {
            while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
            int start = i;
            if (i == line.length())
                throw error("syntax error", "missing tuple value", new Pos(lineNo, i + 1));
            if (line.charAt(i) == '\'') {
                i++;
                StringBuilder decoded = new StringBuilder();
                boolean closed = false;
                while (i < line.length()) {
                    if (line.charAt(i) == '\'') {
                        i++;
                        if (i < line.length() && line.charAt(i) == '\'') { decoded.append('\''); i++; }
                        else { closed = true; break; }
                    } else decoded.append(line.charAt(i++));
                }
                if (!closed)
                    throw error("lexical error", "unterminated quoted string", new Pos(lineNo, start + 1));
                while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
                if (i < line.length() && line.charAt(i) != ',')
                    throw error("syntax error", "expected comma after quoted value", new Pos(lineNo, i + 1));
                values.add(Value.quoted(decoded.toString()));
            } else {
                while (i < line.length() && line.charAt(i) != ',') i++;
                String field = trim(line.substring(start, i));
                if (field.isEmpty())
                    throw error("syntax error", "empty tuple value", new Pos(lineNo, start + 1));
                for (int j = 0; j < field.length(); j++) {
                    char c = field.charAt(j);
                    if (c == ' ' || c == '\t' || c == '(' || c == ')' || c == '\'')
                        throw error("lexical error", "bare string needs single quotes",
                                    new Pos(lineNo, start + 1));
                }
                values.add(numericSpelling(field) ? Value.numeric(field) : Value.quoted(field));
            }
            if (i == line.length()) break;
            i++;
            if (i == line.length())
                throw error("syntax error", "missing tuple value after comma", new Pos(lineNo, i + 1));
        }
        return values.toArray(new Value[0]);
    }
    /** One function per precedence level; loops create left-associated binary ASTs. */
    public static final class Parser {
        final List<Token> tokens;
        int at = 0;
        Parser(List<Token> tokens) { this.tokens = tokens; }
        Token now() { return tokens.get(at); }
        boolean check(TK k) { return now().kind == k; }
        boolean word(String w) { return check(TK.WORD) && now().text.equals(w); }
        boolean match(TK k) { if (check(k)) { at++; return true; } return false; }
        Token expect(TK k, String what) {
            if (!check(k))
                throw error("syntax error", "expected " + what + ", found " + tokenName(now().kind), now().pos);
            return tokens.get(at++);
        }
        Name parseName() {
            Token first = expect(TK.WORD, "attribute name");
            Name name = new Name();
            name.pos = first.pos;
            name.attribute = first.text;
            if (match(TK.DOT)) {
                name.qualifier = first.text;
                name.qualified = true;
                name.attribute = expect(TK.WORD, "attribute after '.'").text;
            }
            return name;
        }
        Operand parseOperand() {
            Operand o = new Operand();
            o.pos = now().pos;
            if (check(TK.NUMBER)) {
                o.literal = true; o.value = Value.numeric(tokens.get(at++).text);
            } else if (check(TK.STRING)) {
                o.literal = true; o.value = Value.quoted(tokens.get(at++).text);
            } else o.name = parseName();
            return o;
        }
        Condition booleanNode(CKind kind, Pos p, Condition left, Condition right) {
            Condition c = new Condition(kind, p);
            c.left = left; c.right = right;
            return c;
        }
        Condition parseCompare() {
            Condition c = new Condition(CKind.COMPARE, now().pos);
            c.lhs = parseOperand();
            switch (now().kind) {
                case EQ: c.cmp = Cmp.EQ; break;
                case NE: c.cmp = Cmp.NE; break;
                case LT: c.cmp = Cmp.LT; break;
                case LE: c.cmp = Cmp.LE; break;
                case GT: c.cmp = Cmp.GT; break;
                case GE: c.cmp = Cmp.GE; break;
                default:
                    throw error("syntax error", "expected comparison operator (=, !=, <, <=, >, >=)", now().pos);
            }
            at++;
            c.rhs = parseOperand();
            return c;
        }
        Condition parseAtom() {
            if (match(TK.LP)) {
                Condition c = parseOr();
                expect(TK.RP, "')' to close condition");
                return c;
            }
            return parseCompare();
        }
        Condition parseNot() {
            if (word("not") && (at + 1 >= tokens.size() || tokens.get(at+1).kind != TK.DOT)) {
                Pos p = now().pos;
                at++;
                return booleanNode(CKind.NOT, p, parseNot(), null);
            }
            return parseAtom();
        }
        Condition parseAnd() {
            Condition left = parseNot();
            while (word("and")) {
                Pos p = now().pos; at++;
                left = booleanNode(CKind.AND, p, left, parseNot());
            }
            return left;
        }
        Condition parseOr() {
            Condition left = parseAnd();
            while (word("or")) {
                Pos p = now().pos; at++;
                left = booleanNode(CKind.OR, p, left, parseAnd());
            }
            return left;
        }
        Expr binary(EKind kind, Pos pos, Expr left, Expr right, Condition condition) {
            Expr e = new Expr(kind, pos);
            e.left = left; e.right = right; e.condition = condition;
            return e;
        }
        Expr parsePrimary() {
            if (match(TK.LP)) {
                Expr e = parseSet();
                expect(TK.RP, "')' to close expression");
                return e;
            }
            Token t = expect(TK.WORD, "relation name or '('");
            Expr e = new Expr(EKind.REF, t.pos);
            e.name = t.text;
            return e;
        }
        Expr parseUnary() {
            if (check(TK.WORD) && at + 1 < tokens.size() && tokens.get(at+1).kind == TK.LB &&
                (word("select") || word("project") || word("rename"))) {
                Token t = tokens.get(at++);
                expect(TK.LB, "'['");
                Expr e;
                if (t.text.equals("select")) {
                    e = new Expr(EKind.SELECT, t.pos);
                    e.condition = parseOr();
                } else if (t.text.equals("project")) {
                    e = new Expr(EKind.PROJECT, t.pos);
                    e.attrs = new ArrayList<>();
                    e.attrs.add(parseName());
                    while (match(TK.COMMA)) e.attrs.add(parseName());
                } else {
                    e = new Expr(EKind.RENAME, t.pos);
                    e.name = expect(TK.WORD, "new relation name").text;
                }
                expect(TK.RB, "']'");
                expect(TK.LP, "'(' for unary input");
                e.left = parseSet();
                expect(TK.RP, "')' to close unary input");
                return e;
            }
            return parsePrimary();
        }
        Expr parseProduct() {
            Expr left = parseUnary();
            while (word("times") || word("join")) {
                Token op = tokens.get(at++);
                boolean join = op.text.equals("join");
                Condition c = null;
                if (join) {
                    expect(TK.LB, "'[' after join");
                    c = parseOr();
                    expect(TK.RB, "']' after join condition");
                }
                left = binary(join ? EKind.JOIN : EKind.TIMES, op.pos, left, parseUnary(), c);
            }
            return left;
        }
        Expr parseIntersection() {
            Expr left = parseProduct();
            while (word("intersect")) {
                Token op = tokens.get(at++);
                left = binary(EKind.INTERSECT, op.pos, left, parseProduct(), null);
            }
            return left;
        }
        Expr parseSet() {
            Expr left = parseIntersection();
            while (word("union") || word("minus")) {
                Token op = tokens.get(at++);
                left = binary(op.text.equals("union") ? EKind.UNION : EKind.MINUS,
                              op.pos, left, parseIntersection(), null);
            }
            return left;
        }
        Expr parse() {
            Expr result = parseSet();
            expect(TK.END, "end of query");
            return result;
        }
    }

    public static String operandText(Operand o) {
        if (!o.literal) return "Attr(" + o.name.display() + ")";
        return o.value.type == Type.NUMBER ? "Num(" + o.value.text + ")" :
               "Str('" + o.value.text + "')";
    }
    public static String conditionText(Condition c) {
        switch (c.kind) {
            case AND: return "And(" + conditionText(c.left) + "," + conditionText(c.right) + ")";
            case OR: return "Or(" + conditionText(c.left) + "," + conditionText(c.right) + ")";
            case NOT: return "Not(" + conditionText(c.left) + ")";
            default:
                String op = c.cmp.name().charAt(0) + c.cmp.name().substring(1).toLowerCase(Locale.ROOT);
                return op + "(" + operandText(c.lhs) + "," + operandText(c.rhs) + ")";
        }
    }
    public static String expressionLabel(Expr e) {
        switch (e.kind) {
            case REF: return "Relation(" + e.name + ")";
            case SELECT: return "Select(cond=" + conditionText(e.condition) + ")";
            case PROJECT:
                List<String> names = new ArrayList<>();
                for (Name n : e.attrs) names.add(n.display());
                return "Project(attrs=[" + String.join(", ", names) + "])";
            case RENAME: return "Rename(name=" + e.name + ")";
            case TIMES: return "Times";
            case JOIN: return "Join(cond=" + conditionText(e.condition) + ")";
            case UNION: return "Union";
            case INTERSECT: return "Intersect";
            default: return "Minus";
        }
    }

    public static Expr parseExpression(String source) { return new Parser(new Scanner(source,1).scan()).parse(); }
    public static Condition parseCondition(String source) {
        Parser parser = new Parser(new Scanner(source,1).scan());
        Condition result = parser.parseOr(); parser.expect(TK.END,"end of condition"); return result;
    }
}
