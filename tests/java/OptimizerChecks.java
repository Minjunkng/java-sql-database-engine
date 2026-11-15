package db;
import java.util.*;
import java.nio.file.*;
import static db.Data.*;
import static db.Storage.*;

public final class OptimizerChecks {
    static void require(boolean b,String s){if(!b)throw new AssertionError(s);}
    public static void main(String[]args)throws Exception{
        try(Store s=new Store(args[0],4,"lru")){
            s.create("R",List.of(new Col("a","INT",0)));Heap h=s.heap("R");for(int i=0;i<23;i++)h.insert(new Object[]{7});
            Map<String,Object>stats=Optimizer.analyze(s,"R",20);Map<String,Object>a=Json.map(Json.map(stats.get("columns")).get("a"));
            require(Json.list(a.get("hist")).size()==20,"n=23,k=20 requires 20 nonempty equi-depth buckets");
            Optimizer o=new Optimizer(s,4);o.optimize(Json.obj("op","select","condition","R.a = 7","child",Json.obj("op","scan","table","R")));
            require(o.selectivity(Syntax.condition("R.a > 7"),23)==0,"strict singleton greater");
            require(o.selectivity(Syntax.condition("R.a < 7"),23)==0,"strict singleton less");
            require(Math.abs(o.selectivity(Syntax.condition("R.a = 7"),23)-1)<1e-9,"equality sums split duplicate buckets");
            require(Optimizer.sortCost(80,4)==560,"sort formula");
            Optimizer.Estimate outer=new Optimizer.Estimate(500,5,4,5);
            Optimizer.Estimate inner=new Optimizer.Estimate(1,1,4,14);
            Map<String,Object>scan=Json.obj("op","seqscan","table","R");
            Map<String,Object>filtered=Json.obj("op","filter","condition","R.a = 7","child",scan);
            require(o.joinPlanCost("nested_loop_join",scan,filtered,outer,inner)==47,
                    "five outer pages plus three full fourteen-page inner scans");
            require(o.joinCost("nested_loop_join",5,1)==8,"BNL primitive formula unchanged");
            require(o.joinCost("hash_join",5,1)==18,"Grace hash primitive formula unchanged");
            require(o.joinCost("sort_merge_join",5,1)==o.sortCost(5,4)+o.sortCost(1,4)+6,"SMJ primitive formula unchanged");
        }
        try(Store s=new Store(Path.of(args[0]).resolve("dp-example").toString(),32,"lru")){
            s.create("A",List.of(new Col("x","INT",0)));
            s.create("B",List.of(new Col("x","INT",0),new Col("y","INT",0)));
            s.create("C",List.of(new Col("y","INT",0)));
            int[]rows={5000,500,20000},pages={100,10,400};
            String[]names={"A","B","C"};
            for(int i=0;i<names.length;i++){
                Table t=s.table(names[i]);t.tuples=rows[i];t.pages=pages[i];
                Map<String,Object>columns=new LinkedHashMap<>();
                for(Col c:t.schema)columns.put(c.name(),Json.obj("ndv",i==0?2500:i==1?500:5000,"hist",List.of()));
                t.statistics=Json.obj("n_tuples",rows[i],"n_pages",pages[i],"width",40,"columns",columns);
            }
            Map<String,Object>a=Json.obj("op","scan","table","A"),b=Json.obj("op","scan","table","B"),c=Json.obj("op","scan","table","C");
            Map<String,Object>ab=Json.obj("op","join","condition","A.x = B.x","left",a,"right",b);
            Optimizer o=new Optimizer(s,32);
            Map<String,Object>best=o.optimize(Json.obj("op","join","condition","B.y = C.y","left",ab,"right",c));
            require(((Number)best.get("est_cost")).doubleValue()==530,"M4 DP worked example chooses cost 530");
            Map<String,Object>ac=o.dp.stream().filter(row->Json.list(row.get("subset")).equals(List.of(0,2))).findFirst().orElseThrow();
            require(ac.get("cost")==null,"M4 binary graph omits the disconnected A,C subset");
            require(410+40+Math.ceil(40.0/30)*100==650,"M4 alternative arithmetic is 650, not printed 550");
        }
        System.out.println("Optimizer histogram and cost checks passed");
    }
}
