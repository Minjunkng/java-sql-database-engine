import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/** Pure reusable Bonus 1 library layer. */
public class RAOperators extends RAParser {
    public static final class BoundOperand {
        final boolean literal;
        final Value value;
        final int index;
        final Type type;
        BoundOperand(boolean literal, Value value, int index, Type type) {
            this.literal = literal; this.value = value; this.index = index; this.type = type;
        }
    }
    public static final class BoundCondition {
        CKind kind;
        Cmp cmp;
        Pos pos;
        BoundOperand lhs, rhs;
        BoundCondition left, right;
    }
    public static int resolve(Name n, List<Column> schema) {
        int found = -1;
        for (int i = 0; i < schema.size(); i++) {
            Column c = schema.get(i);
            if (c.name.equals(n.attribute) && (!n.qualified || c.qualifier.equals(n.qualifier))) {
                if (found >= 0)
                    throw error("name error", "ambiguous attribute '" + n.display() +
                                "'; use a qualifier", n.pos);
                found = i;
            }
        }
        if (found < 0) throw error("name error", "unknown attribute '" + n.display() + "'", n.pos);
        return found;
    }
    public static BoundOperand bindOperand(Operand o, List<Column> schema) {
        if (o.literal) return new BoundOperand(true, o.value, -1, o.value.type);
        int i = resolve(o.name, schema);
        return new BoundOperand(false, null, i, schema.get(i).type);
    }
    public static BoundCondition bind(Condition c, List<Column> schema) {
        BoundCondition b = new BoundCondition();
        b.kind = c.kind; b.cmp = c.cmp; b.pos = c.pos;
        if (c.kind == CKind.COMPARE) {
            b.lhs = bindOperand(c.lhs, schema);
            b.rhs = bindOperand(c.rhs, schema);
            if (b.lhs.type != Type.UNKNOWN && b.rhs.type != Type.UNKNOWN &&
                b.lhs.type != b.rhs.type)
                throw error("type error", "cannot compare " + typeName(b.lhs.type) +
                            " with " + typeName(b.rhs.type), c.pos);
        }
        if (c.left != null) b.left = bind(c.left, schema);
        if (c.right != null) b.right = bind(c.right, schema);
        return b;
    }
    public static Value boundValue(BoundOperand b, Value[] left, Value[] right, int width) {
        if (b.literal) return b.value;
        return b.index < width ? left[b.index] : right[b.index - width];
    }
    public static boolean conditionTrue(BoundCondition c, Value[] left, Value[] right, int width) {
        switch (c.kind) {
            case AND: return conditionTrue(c.left, left, right, width) &&
                             conditionTrue(c.right, left, right, width);
            case OR: return conditionTrue(c.left, left, right, width) ||
                            conditionTrue(c.right, left, right, width);
            case NOT: return !conditionTrue(c.left, left, right, width);
            default:
                int order = compare(boundValue(c.lhs, left, right, width),
                                    boundValue(c.rhs, left, right, width), c.pos);
                switch (c.cmp) {
                    case EQ: return order == 0;
                    case NE: return order != 0;
                    case LT: return order < 0;
                    case LE: return order <= 0;
                    case GT: return order > 0;
                    case GE: return order >= 0;
                    default: throw new IllegalStateException("missing comparison operator");
                }
        }
    }
    public static final class Counter {
        final String op;
        long count = 0;
        Counter(String op) { this.op = op; }
    }
    public static List<Column> productSchema(Relation a, Relation b, Pos p) {
        List<Column> schema = new ArrayList<>(a.schema);
        schema.addAll(b.schema);
        for (int i = 0; i < schema.size(); i++)
            for (int j = 0; j < i; j++)
                if (schema.get(i).qualifier.equals(schema.get(j).qualifier) &&
                    schema.get(i).name.equals(schema.get(j).name))
                    throw error("schema error", "duplicate qualified attribute '" +
                                schema.get(i).qualifier + "." + schema.get(i).name + "'", p);
        return schema;
    }
    public static void setCompatibility(Relation left, Relation right, Pos p) {
        if (left.schema.size() != right.schema.size())
            throw error("schema error", "set operands have different attribute counts", p);
        for (int i = 0; i < left.schema.size(); i++) {
            Column a = left.schema.get(i), b = right.schema.get(i);
            if (!a.name.equals(b.name))
                throw error("schema error", "set operands differ at attribute " + (i + 1) +
                            ": '" + a.name + "' versus '" + b.name + "'", p);
            if (a.type != Type.UNKNOWN && b.type != Type.UNKNOWN && a.type != b.type)
                throw error("schema error", "set operands have incompatible types at '" + a.name + "'", p);
        }
    }
    public static Value[] combine(Value[] a, Value[] b) {
        Value[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
    public static long[] smallIntegers(Relation rel, int col) {
        long[] keys = new long[rel.rows.size()];
        for (int i = 0; i < keys.length; i++) {
            Long n = rel.rows.get(i)[col].smallInteger;
            if (n == null) return null;
            keys[i] = n;
        }
        return keys;
    }

    /** Evaluate children before parents; no algebraic rewrites or indexed joins. */
    public static Relation evaluate(Expr e, Map<String, Relation> catalog, List<Counter> metrics) {
        return evaluate(e,catalog::get,metrics,false);
    }
    public static Relation evaluateBags(Expr e, Function<String,Relation> source, List<Counter> metrics) {
        return evaluate(e,source,metrics,true);
    }
    private static Relation evaluate(Expr e, Function<String,Relation> source, List<Counter> metrics, boolean bags) {
        if (e.kind == EKind.REF) {
            Relation found = source.apply(e.name);
            if (found == null) throw error("name error", "unknown relation '" + e.name + "'", e.pos);
            return found.copy();
        }
        Relation left = evaluate(e.left, source, metrics, bags);
        if (e.kind == EKind.SELECT) {
            BoundCondition condition = bind(e.condition, left.schema);
            Counter counter = new Counter("select");
            metrics.add(counter);
            Relation result = new Relation();
            result.schema.addAll(left.schema);
            for (Value[] row : left.rows) {
                counter.count++;
                if (conditionTrue(condition, row, null, left.schema.size())) result.rows.add(row);
            }
            return result;
        }
        if (e.kind == EKind.PROJECT) {
            Relation result = new Relation();
            List<Integer> positions = new ArrayList<>();
            for (Name name : e.attrs) {
                int col = resolve(name, left.schema);
                if (positions.contains(col))
                    throw error("schema error", "duplicate projection attribute '" + name.display() + "'", name.pos);
                positions.add(col);
                result.schema.add(left.schema.get(col));
            }
            RowIndex unique = new RowIndex();
            for (Value[] row : left.rows) {
                Value[] projected = new Value[positions.size()];
                for (int i = 0; i < projected.length; i++) projected[i] = row[positions.get(i)];
                if (bags) result.rows.add(projected); else unique.add(projected);
            }
            result.rows.addAll(unique.rows);
            return result;
        }
        if (e.kind == EKind.RENAME) {
            for (int i = 0; i < left.schema.size(); i++) {
                Column old = left.schema.get(i);
                left.schema.set(i, new Column(e.name, old.name, old.type));
                for (int j = 0; j < i; j++)
                    if (old.name.equals(left.schema.get(j).name))
                        throw error("schema error", "rename creates duplicate qualified attribute '" +
                                    e.name + "." + old.name + "'", e.pos);
            }
            return left;
        }

        Relation right = evaluate(e.right, source, metrics, bags);
        if (e.kind == EKind.TIMES || e.kind == EKind.JOIN) {
            Relation result = new Relation();
            result.schema.addAll(productSchema(left, right, e.pos));
            if (e.kind == EKind.TIMES) {
                for (Value[] a : left.rows) for (Value[] b : right.rows) result.rows.add(combine(a, b));
                return result;
            }
            BoundCondition condition = bind(e.condition, result.schema);
            Counter counter = new Counter("join");
            metrics.add(counter);
            int width = left.schema.size();
            boolean fast = condition.kind == CKind.COMPARE && condition.cmp == Cmp.EQ &&
                           !condition.lhs.literal && !condition.rhs.literal &&
                           ((condition.lhs.index < width && condition.rhs.index >= width) ||
                            (condition.rhs.index < width && condition.lhs.index >= width)) &&
                           condition.lhs.type == Type.NUMBER && condition.rhs.type == Type.NUMBER;
            long[] leftKeys = null, rightKeys = null;
            if (fast) {
                int leftCol = condition.lhs.index < width ? condition.lhs.index : condition.rhs.index;
                int rightCol = condition.lhs.index >= width ?
                               condition.lhs.index - width : condition.rhs.index - width;
                leftKeys = smallIntegers(left, leftCol);
                rightKeys = smallIntegers(right, rightCol);
                fast = leftKeys != null && rightKeys != null;
            }
            if (fast) {
                for (int i = 0; i < left.rows.size(); i++) {
                    long key = leftKeys[i];
                    for (int j = 0; j < right.rows.size(); j++) {
                        counter.count++;
                        if (key == rightKeys[j])
                            result.rows.add(combine(left.rows.get(i), right.rows.get(j)));
                    }
                }
            } else {
                for (Value[] a : left.rows) for (Value[] b : right.rows) {
                    counter.count++;
                    if (conditionTrue(condition, a, b, width)) result.rows.add(combine(a, b));
                }
            }
            return result;
        }
        setCompatibility(left, right, e.pos);
        Relation result = new Relation();
        for (int i = 0; i < left.schema.size(); i++) {
            Column col = left.schema.get(i);
            Type type = e.kind == EKind.UNION && col.type == Type.UNKNOWN ?
                        right.schema.get(i).type : col.type;
            result.schema.add(new Column(col.qualifier, col.name, type));
        }
        if (e.kind == EKind.UNION) {
            RowIndex unique = new RowIndex();
            for (Value[] row : left.rows) unique.add(row);
            for (Value[] row : right.rows) unique.add(row);
            result.rows.addAll(unique.rows);
            return result;
        }
        RowIndex rightIndex = new RowIndex();
        for (Value[] row : right.rows) rightIndex.add(row);
        RowIndex unique = new RowIndex();
        for (Value[] row : left.rows) {
            boolean present = rightIndex.contains(row);
            if ((e.kind == EKind.INTERSECT && present) || (e.kind == EKind.MINUS && !present))
                unique.add(row);
        }
        result.rows.addAll(unique.rows);
        return result;
    }
}
