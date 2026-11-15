import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Backward-compatible Bonus 1 CLI; library code is in the four RA layers. */
public final class RA extends RAOperators {
    private static volatile long benchmarkSink;
    static Map<String, Relation> readCatalog(String file) {
        List<String> lines;
        try { lines = Files.readAllLines(Path.of(file), StandardCharsets.UTF_8); }
        catch (IOException e) { throw error("input error", "cannot open relation file '" + file + "'", new Pos(1, 1)); }
        Map<String, Relation> catalog = new HashMap<>();
        Header header = null;
        Relation current = null;
        RowIndex unique = null;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            int lineNo = index + 1;
            if (ignoredLine(line)) continue;
            if (header == null) {
                header = parseHeader(line, lineNo);
                if (catalog.containsKey(header.name))
                    throw error("schema error", "duplicate relation '" + header.name + "'", new Pos(lineNo, 1));
                current = new Relation();
                for (String attr : header.attrs)
                    current.schema.add(new Column(header.name, attr, Type.UNKNOWN));
                unique = new RowIndex();
            } else if (trim(line).equals("}")) {
                current.rows.addAll(unique.rows);
                catalog.put(header.name, current);
                header = null; current = null; unique = null;
            } else {
                Value[] row = parseTupleLine(line, lineNo);
                if (row.length != header.attrs.size())
                    throw error("schema error", "relation '" + header.name + "' expects " +
                                header.attrs.size() + " values per tuple, got " + row.length, new Pos(lineNo, 1));
                for (int j = 0; j < row.length; j++) {
                    Column col = current.schema.get(j);
                    if (col.type == Type.UNKNOWN)
                        current.schema.set(j, new Column(col.qualifier, col.name, row[j].type));
                    else if (col.type != row[j].type)
                        throw error("type error", "attribute '" + col.name + "' mixes " +
                                    typeName(col.type) + " and " + typeName(row[j].type), new Pos(lineNo, 1));
                }
                unique.add(row);
            }
        }
        if (header != null)
            throw error("syntax error", "missing closing '}' for relation '" + header.name + "'",
                        new Pos(lines.size() + 1, 1));
        return catalog;
    }

    static void printTree(Expr e, int depth) {
        System.out.println("  ".repeat(depth) + expressionLabel(e));
        if (e.left != null) printTree(e.left, depth + 1);
        if (e.right != null) printTree(e.right, depth + 1);
    }

    static void printRelation(Relation r, boolean countOnly) {
        List<String> names = new ArrayList<>();
        for (Column c : r.schema) names.add(c.qualifier + "." + c.name);
        System.out.println("schema: [" + String.join(", ", names) + "]");
        System.out.println("rows: " + r.rows.size());
        if (countOnly) return;
        System.out.println("{");
        for (Value[] row : r.rows) {
            List<String> parts = new ArrayList<>();
            for (Value v : row) parts.add(v.output());
            System.out.println("  " + String.join(", ", parts));
        }
        System.out.println("}");
    }

    static int run(String[] args) {
        String data = null, query = null;
        boolean tree = false, metrics = false, countOnly = false;
        int warmup = 0, batch = 1;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ((arg.equals("--data") || arg.equals("--query") || arg.equals("--tree") ||
                 arg.equals("--warmup") || arg.equals("--batch")) && i + 1 < args.length) {
                String val = args[++i];
                if (arg.equals("--data")) data = val;
                else if (arg.equals("--warmup") || arg.equals("--batch")) {
                    int parsed;
                    try { parsed = Integer.parseInt(val); }
                    catch (NumberFormatException ex) {
                        throw error("input error", arg + " must be an integer", new Pos(1,1));
                    }
                    if (arg.equals("--warmup")) {
                        if (parsed < 0 || parsed > 10)
                            throw error("input error", "--warmup must be between 0 and 10", new Pos(1,1));
                        warmup = parsed;
                    } else {
                        if (parsed < 1 || parsed > 1000)
                            throw error("input error", "--batch must be between 1 and 1000", new Pos(1,1));
                        batch = parsed;
                    }
                } else {
                    if (query != null)
                        throw error("input error", "give exactly one query or tree expression", new Pos(1,1));
                    query = val;
                    tree = arg.equals("--tree");
                }
            } else if (arg.equals("--metrics")) metrics = true;
            else if (arg.equals("--count-only")) countOnly = true;
            else if (arg.equals("--help")) {
                System.out.println("Usage: java -cp build RA --data relations.ra --query 'EXPRESSION' " +
                                   "[--metrics] [--count-only] [--warmup N] [--batch N]");
                System.out.println("       java -cp build RA --tree 'EXPRESSION'");
                return 0;
            } else throw error("input error", "unrecognized or incomplete option '" + arg + "'", new Pos(1,1));
        }
        if (query == null || query.isEmpty())
            throw error("input error", "provide --query or --tree with an expression", new Pos(1,1));
        Expr ast = new Parser(new Scanner(query, 1).scan()).parse();
        if (tree) { printTree(ast, 0); return 0; }
        if (data == null)
            throw error("input error", "provide --data with relation definitions", new Pos(1,1));
        Map<String, Relation> catalog = readCatalog(data);
        for (int i = 0; i < warmup; i++) evaluate(ast, catalog, new ArrayList<>());
        List<Counter> counters = new ArrayList<>();
        long start = System.nanoTime();
        Relation result = null;
        long checksum = 0;
        for (int i = 0; i < batch; i++) {
            List<Counter> oneRun = new ArrayList<>();
            result = evaluate(ast, catalog, oneRun);
            checksum += result.rows.size();
            if (i == batch - 1) counters = oneRun;
        }
        benchmarkSink = checksum;
        long elapsed = System.nanoTime() - start;
        printRelation(result, countOnly);
        if (metrics) {
            int joins = 0, selects = 0;
            for (Counter c : counters) {
                if (c.op.equals("join"))
                    System.err.println("join_" + (++joins) + "_comparisons=" + c.count);
                else System.err.println("select_" + (++selects) + "_evaluations=" + c.count);
            }
            System.err.printf(Locale.US, "elapsed_seconds=%.9f%n", elapsed / 1e9 / batch);
        }
        return 0;
    }
    public static void main(String[] args) {
        try { System.exit(run(args)); }
        catch (RAError e) {
            System.err.println(e.category + " at " + e.pos.line + ":" + e.pos.column + ": " + e.getMessage());
            System.exit(2);
        }
        catch (Exception e) {
            System.err.println("internal error: " + e.getMessage());
            System.exit(3);
        }
    }
}
