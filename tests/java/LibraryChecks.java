import java.util.*;
/** Layer imports, condition API, JSON round trips, and bag projection. */
public class LibraryChecks {
    public static void main(String[]args) {
        String[]expressions={"R","select[R.a=1 and not (R.b='x' or R.a<0)](R)","project[R.a](R)","rename[S](R)","R times S","R join[R.a=S.a] S","R union S","R intersect S","R minus S"};
        for(String s:expressions){RATree.Expr a=RAParser.parseExpression(s);String json=RATree.toJson(a);if(!json.equals(RATree.toJson(RATree.fromJson(json))))throw new AssertionError(s);}
        RAParser.parseCondition("R.a = S.a and not R.b='x'");
        RATree.Relation r=new RATree.Relation();r.schema.add(new RATree.Column("R","a",RATree.Type.NUMBER));r.rows.add(new RATree.Value[]{RATree.Value.numeric("1")});r.rows.add(new RATree.Value[]{RATree.Value.numeric("1")});
        RATree.Relation out=RAOperators.evaluateBags(RAParser.parseExpression("project[R.a](R)"),name->r,new ArrayList<>());
        if(out.rows.size()!=2)throw new AssertionError("bag projection removed duplicates");
        if(!db.Json.write(RATree.toLogicalPlan(RAParser.parseExpression("project[R.a](R)"))).contains("scan"))throw new AssertionError("logical adapter");
        System.out.println("Pure library and AST checks passed");
    }
}
