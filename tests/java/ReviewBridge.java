import java.util.*;
import db.*;

/** Small probes for the original algebra's Java-only integration boundaries. */
public final class ReviewBridge {
    public static void main(String[] args) throws Exception {
        try {
            if (args[0].equals("adapter")) {
                try (Storage.Store store = new Storage.Store(args[1], 4, "lru")) {
                    String expression = args.length > 2 ? args[2] : "project[a](R)";
                    Map<String,Object> logical = RATree.toLogicalPlan(RAParser.parseExpression(expression));
                    Map<String,Object> physical = new Optimizer(store, 4).optimize(logical);
                    Execution.Op root = Execution.build(store, physical);
                    List<Object> rows = new ArrayList<>();
                    try {
                        root.open();
                        Object[] row;
                        while ((row = root.next()) != null) rows.add(Arrays.asList(row));
                    } finally {
                        root.close();
                    }
                    System.out.println(Json.write(Json.obj("rows", rows)));
                }
            } else {
                RATree.Relation left = new RATree.Relation();
                left.schema.add(new RATree.Column("R", "a", RATree.Type.NUMBER));
                left.rows.add(new RATree.Value[] {RATree.Value.numeric("1")});
                left.rows.add(new RATree.Value[] {RATree.Value.numeric("1")});
                RATree.Relation right = new RATree.Relation();
                right.schema.add(new RATree.Column("S", "a", RATree.Type.NUMBER));
                right.rows.add(new RATree.Value[] {RATree.Value.numeric(args[0].equals("intersect") ? "1" : "2")});
                RATree.Expr tree = RAParser.parseExpression("R " + args[0] + " S");
                RATree.Relation result = RAOperators.evaluateBags(tree, name -> name.equals("R") ? left : right, new ArrayList<>());
                List<Object> rows = new ArrayList<>();
                for (RATree.Value[] row : result.rows) rows.add(List.of(row[0].number));
                System.out.println(Json.write(Json.obj("rows", rows, "logical", RATree.toLogicalPlan(tree))));
            }
        } catch (Exception ex) {
            System.out.println(Json.write(Json.obj("error", ex.getMessage())));
        }
    }
}
