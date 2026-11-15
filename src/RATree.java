import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
/** Pure reusable Bonus 1 library layer. */
public class RATree {
    public static final class Pos {
        final int line, column;
        Pos(int line, int column) {
            this.line = line;
            this.column = column;
        }
    }
    public static final class RAError extends RuntimeException {
        final String category;
        final Pos pos;
        RAError(String category, String message, Pos pos) {
            super(message);
            this.category = category;
            this.pos = pos;
        }
    }
    public static RAError error(String category, String message, Pos pos) {
        return new RAError(category, message, pos);
    }
    public static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }
    public static boolean letter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
    public static boolean identStart(char c) {
        return letter(c) || c == '_';
    }
    public static boolean identPart(char c) {
        return identStart(c) || digit(c);
    }
    public enum TK {
        WORD, NUMBER, STRING, LP, RP, LB, RB, LBRACE, RBRACE, COMMA, DOT, EQ, NE, LT, LE, GT, GE, END
    }
    public static final class Token {
        final TK kind;
        final String text;
        final Pos pos;
        Token(TK kind, String text, Pos pos) {
            this.kind = kind;
            this.text = text;
            this.pos = pos;
        }
    }
    public static String tokenName(TK kind) {
        switch (kind) {
            case WORD: return "identifier";
            case NUMBER: return "number";
            case STRING: return "string";
            case LP: return "(";
            case RP: return ")";
            case LB: return "[";
            case RB: return "]";
            case LBRACE: return "{";
            case RBRACE: return "}";
            case COMMA: return ",";
            case DOT: return ".";
            case EQ: return "=";
            case NE: return "!=";
            case LT: return "<";
            case LE: return "<=";
            case GT: return ">";
            case GE: return ">=";
            default: return "end of input";
        }
    }
    /** Lexes one character at a time. Only whole-line // comments are skipped. */
    public enum Type {
        UNKNOWN, NUMBER, STRING
    }
    public static final class Value {
        final Type type;
        final BigDecimal number;
        final String text;
        final Long smallInteger;
        private Value(Type type, BigDecimal number, String text, Long smallInteger) {
            this.type = type;
            this.number = number;
            this.text = text;
            this.smallInteger = smallInteger;
        }
        static Value numeric(String spelling) {
            BigDecimal normalized = new BigDecimal(spelling).stripTrailingZeros();
            Long small = null;
            if (normalized.scale() <= 0) {
                try {
                    small = normalized.longValueExact();
                }
                catch (ArithmeticException ignored) {
                    /* arbitrary precision remains supported */
                }
            }
            return new Value(Type.NUMBER, normalized, spelling, small);
        }
        static Value quoted(String content) {
            return new Value(Type.STRING, null, content, null);
        }
        String output() {
            if (type == Type.NUMBER) return number.toPlainString();
            return "'" + text.replace("'", "''") + "'";
        }
    }
    public static String typeName(Type t) {
        return t.name();
    }
    public static boolean sameValue(Value a, Value b) {
        if (a.type != b.type) return false;
        if (a.type == Type.STRING) return a.text.equals(b.text);
        if (a.smallInteger != null && b.smallInteger != null) return a.smallInteger.longValue() == b.smallInteger.longValue();
        return a.number.compareTo(b.number) == 0;
    }
    public static int stringCodePointCompare(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i), cb = b.codePointAt(j);
            if (ca != cb) return Integer.compare(ca, cb);
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
    public static int compare(Value a, Value b, Pos p) {
        if (a.type != b.type) throw error("type error", "cannot compare " + typeName(a.type) + " with " + typeName(b.type), p);
        return a.type == Type.NUMBER ? a.number.compareTo(b.number) : stringCodePointCompare(a.text, b.text);
    }
    public static boolean tupleEqual(Value[] a, Value[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (!sameValue(a[i], b[i])) return false;
        return true;
    }
    public static int tupleHash(Value[] row) {
        int hash = 1;
        for (Value v : row) {
            int part = v.type == Type.NUMBER ? v.number.hashCode() : v.text.hashCode();
            hash = 31 * hash + 31 * v.type.hashCode() + part;
        }
        return hash;
    }
    /** Hash buckets reduce candidates; tupleEqual is the duplicate rule. */
    public static final class RowIndex {
        final List<Value[]> rows = new ArrayList<>();
        final Map<Integer, List<Integer>> buckets = new HashMap<>();
        boolean contains(Value[] row) {
            List<Integer> bucket = buckets.get(tupleHash(row));
            if (bucket != null) for (int idx : bucket) if (tupleEqual(rows.get(idx), row)) return true;
            return false;
        }
        boolean add(Value[] row) {
            int hash = tupleHash(row);
            List<Integer> bucket = buckets.computeIfAbsent(hash, ignored -> new ArrayList<>());
            for (int idx : bucket) if (tupleEqual(rows.get(idx), row)) return false;
            bucket.add(rows.size());
            rows.add(row);
            return true;
        }
    }
    public static final class Column {
        final String qualifier, name;
        final Type type;
        Column(String qualifier, String name, Type type) {
            this.qualifier = qualifier;
            this.name = name;
            this.type = type;
        }
    }
    public static final class Relation {
        final List<Column> schema = new ArrayList<>();
        final List<Value[]> rows = new ArrayList<>();
        Relation copy() {
            Relation r = new Relation();
            r.schema.addAll(schema);
            r.rows.addAll(rows);
            // rows and Value objects are never mutated
            return r;
        }
    }
    public static final class Header {
        final String name;
        final List<String> attrs;
        Header(String name, List<String> attrs) {
            this.name = name;
            this.attrs = attrs;
        }
    }
    public static final class Name {
        String qualifier, attribute;
        boolean qualified;
        Pos pos;
        String display() {
            return qualified ? qualifier + "." + attribute : attribute;
        }
    }
    public static final class Operand {
        boolean literal;
        Value value;
        Name name;
        Pos pos;
    }
    public enum CKind {
        AND, OR, NOT, COMPARE
    }
    public enum Cmp {
        EQ, NE, LT, LE, GT, GE
    }
    public static final class Condition {
        CKind kind;
        Cmp cmp;
        Pos pos;
        Operand lhs, rhs;
        Condition left, right;
        Condition(CKind kind, Pos pos) {
            this.kind = kind;
            this.pos = pos;
        }
    }
    public enum EKind {
        REF, SELECT, PROJECT, RENAME, TIMES, JOIN, UNION, INTERSECT, MINUS
    }
    public static final class Expr {
        EKind kind;
        Pos pos;
        String name;
        List<Name> attrs;
        Condition condition;
        Expr left, right;
        Expr(EKind kind, Pos pos) {
            this.kind = kind;
            this.pos = pos;
        }
    }
    /** Lossless AST JSON, independent of the parser and any catalog. */
    public static String toJson(Expr e) {
        return db.Json.write(exprJson(e));
    }
    public static Expr fromJson(String json) {
        return exprFromJson(db.Json.map(db.Json.parse(json)));
    }
    private static Map<String,Object> exprJson(Expr e) {
        Map<String,Object> m=db.Json.obj("kind",e.kind.name());
        if(e.name!=null)m.put("name",e.name);
        if(e.attrs!=null)m.put("attrs",e.attrs.stream().map(Name::display).toList());
        if(e.condition!=null)m.put("condition",condJson(e.condition));
        if(e.left!=null)m.put("left",exprJson(e.left));
        if(e.right!=null)m.put("right",exprJson(e.right));
        return m;
    }
    private static Map<String,Object> condJson(Condition c) {
        Map<String,Object> m=db.Json.obj("kind",c.kind.name());
        if(c.kind==CKind.COMPARE) {
            m.put("cmp",c.cmp.name());
            m.put("lhs",argJson(c.lhs));
            m.put("rhs",argJson(c.rhs));
        }
        if(c.left!=null)m.put("left",condJson(c.left));
        if(c.right!=null)m.put("right",condJson(c.right));
        return m;
    }
    private static Object argJson(Operand a) {
        return a.literal?db.Json.obj("literal",a.value.type.name(),"value",a.value.text):db.Json.obj("column",a.name.display());
    }
    private static Name nameFromString(String text) {
        Name n=new Name();
        int dot=text.indexOf('.');
        n.qualified=dot>=0;
        n.qualifier=dot<0?null:text.substring(0,dot);
        n.attribute=text.substring(dot+1);
        n.pos=new Pos(1,1);
        return n;
    }
    private static Operand argFromJson(Object json) {
        Map<String,Object> m=db.Json.map(json);
        Operand a=new Operand();
        a.pos=new Pos(1,1);
        a.literal=m.containsKey("literal");
        if(a.literal)a.value=db.Json.text(m,"literal").equals("NUMBER")?Value.numeric(db.Json.text(m,"value")):Value.quoted(db.Json.text(m,"value"));
        else a.name=nameFromString(db.Json.text(m,"column"));
        return a;
    }
    private static Condition condFromJson(Object json) {
        Map<String,Object> m=db.Json.map(json);
        Condition c=new Condition(CKind.valueOf(db.Json.text(m,"kind")),new Pos(1,1));
        if(c.kind==CKind.COMPARE) {
            c.cmp=Cmp.valueOf(db.Json.text(m,"cmp"));
            c.lhs=argFromJson(m.get("lhs"));
            c.rhs=argFromJson(m.get("rhs"));
        }
        if(m.containsKey("left"))c.left=condFromJson(m.get("left"));
        if(m.containsKey("right"))c.right=condFromJson(m.get("right"));
        return c;
    }
    private static Expr exprFromJson(Map<String,Object> m) {
        Expr e=new Expr(EKind.valueOf(db.Json.text(m,"kind")),new Pos(1,1));
        if(m.containsKey("name"))e.name=db.Json.text(m,"name");
        if(m.containsKey("attrs")) {
            e.attrs=new ArrayList<>();
            for(Object a:db.Json.list(m.get("attrs")))e.attrs.add(nameFromString(db.Json.str(a)));
        }
        if(m.containsKey("condition"))e.condition=condFromJson(m.get("condition"));
        if(m.containsKey("left"))e.left=exprFromJson(db.Json.map(m.get("left")));
        if(m.containsKey("right"))e.right=exprFromJson(db.Json.map(m.get("right")));
        return e;
    }
    public static String conditionSource(Condition c) {
        if(c.kind==CKind.NOT)return "not ("+conditionSource(c.left)+")";
        if(c.kind==CKind.AND||c.kind==CKind.OR)return "("+conditionSource(c.left)+") "+c.kind.name().toLowerCase(Locale.ROOT)+" ("+conditionSource(c.right)+")";
        String op=switch(c.cmp) {
            case EQ->"=";
            case NE->"<>";
            case LT->"<";
            case LE->"<=";
            case GT->">";
            case GE->">=";
        }
        ;
        return (c.lhs.literal?c.lhs.value.output():c.lhs.name.display())+" "+op+" "+(c.rhs.literal?c.rhs.value.output():c.rhs.name.display());
    }
    /** The original algebra can enter exactly the same optimizer as SQL. */
    public static Map<String,Object> toLogicalPlan(Expr e) {
        if(e.kind==EKind.REF)return db.Json.obj("op","scan","table",e.name);
        String op=switch(e.kind) {
            case SELECT->"select";
            case PROJECT->"project";
            case RENAME->"rename";
            case TIMES->"cross";
            case JOIN->"join";
            case UNION->"union";
            case INTERSECT->"intersect";
            case MINUS->"except";
            default->throw new IllegalStateException();
        }
        ;
        Map<String,Object> m=db.Json.obj("op",op);
        if(e.kind==EKind.PROJECT)m.put("columns",e.attrs.stream().map(Name::display).toList());
        if(e.kind==EKind.RENAME)m.put("to",e.name);
        if(e.condition!=null)m.put("condition",conditionSource(e.condition));
        if(e.right==null)m.put("child",toLogicalPlan(e.left));
        else {
            m.put("left",toLogicalPlan(e.left));
            m.put("right",toLogicalPlan(e.right));
        }
        return m;
    }
}
