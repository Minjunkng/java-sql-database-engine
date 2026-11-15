package db;
import java.io.*;
import java.util.*;
import static db.Data.*;
import static db.Storage.*;
import static db.Syntax.*;
import static db.Json.obj;
/** Deterministic rewrites and Selinger-style left-deep enumeration (six leaves). */
public final class Optimizer {
    public final Store store;
    public final int frames;
    public final Set<Integer> disabled=new HashSet<>();
    public final List<Map<String,Object>> dp=new ArrayList<>();
    private final Map<String,Map<String,Object>> columns=new HashMap<>();
    public Optimizer(Store s,int b) {
        if(b<4)throw new IllegalArgumentException("execution and optimizer require at least 4 frames");
        store=s;
        frames=b;
    }
    static String op(Map<String,Object>p) {
        return Json.text(p,"op");
    }
    static Map<String,Object>child(Map<String,Object>p) {
        return Json.map(p.get("child"));
    }
    static Map<String,Object>left(Map<String,Object>p) {
        return Json.map(p.get("left"));
    }
    static Map<String,Object>right(Map<String,Object>p) {
        return Json.map(p.get("right"));
    }
    public static Map<String,Object> copy(Map<String,Object>p) {
        return Json.map(Json.parse(Json.write(p)));
    }
    public static Map<String,Object> naive(Map<String,Object>logical) {
        Map<String,Object>p=copy(logical);
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,naive(Json.map(p.get(k))));
        switch(op(p)) {
            case "scan":p.put("op","seqscan");
            break;
            case "select":p.put("op","filter");
            break;
            case "join":p.put("op","nested_loop_join");
            break;
            case "cross":p.put("op","nested_loop_join");
            p.put("condition","1 = 1");
            break;
            case "group_by","distinct":p.putIfAbsent("mode","sort");
            break;
        }
        return p;
    }
    public List<Col> schema(Map<String,Object>p) {
        return Execution.build(store,naive(p)).schema;
    }
    Set<String> names(Map<String,Object>p) {
        Set<String>s=new LinkedHashSet<>();
        for(Col c:schema(p))s.add(c.name());
        return s;
    }
    public Map<String,Object> optimize(Map<String,Object>logical) {
        Map<String,Object>p=normalizeOrder(copy(logical));
        p=qualify(p);
        schema(p);
        collect(p);
        p=rewrite(p);
        p=physical(p);
        if(!disabled.contains(6))p=prune(p,new LinkedHashSet<>(names(p)));
        if(!disabled.contains(7))p=clean(p);
        annotate(p);
        return p;
    }
    /** Bind legacy spellings before rewrites compare column-name sets. */
    Map<String,Object> qualify(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,qualify(Json.map(p.get(k))));
        String o=op(p);
        List<Col>input;
        if(p.containsKey("child"))input=schema(child(p));
        else if(p.containsKey("left")) {
            input=new ArrayList<>(schema(left(p)));
            input.addAll(schema(right(p)));
        }
        else return p;
        if(p.containsKey("condition"))p.put("condition",condition(Json.text(p,"condition")).rename(n->input.get(index(input,n)).name()).text());
        if(o.equals("project"))p.put("columns",Execution.strings(p.get("columns")).stream().map(n->input.get(index(input,n)).name()).toList());
        if(o.equals("group_by")) {
            p.put("keys",Execution.strings(p.get("keys")).stream().map(n->input.get(index(input,n)).name()).toList());
            List<Object>aggs=new ArrayList<>();
            for(Object value:Json.list(p.get("aggregates"))) {
                List<Object>a=new ArrayList<>(Json.list(value));
                String n=Json.str(a.get(1));
                if(!n.equals("*")) {
                    String resolved=input.get(index(input,n)).name();
                    if(!resolved.equals(n)&&a.size()==2)a.add(Execution.aggregateName(Json.str(a.get(0)),n));
                    a.set(1,resolved);
                }
                aggs.add(a);
            }
            p.put("aggregates",aggs);
        }
        if(o.equals("sort")) {
            List<Object>keys=new ArrayList<>();
            for(Object value:Json.list(p.get("keys"))) {
                List<Object>k=Json.list(value);
                keys.add(List.of(input.get(index(input,Json.str(k.get(0)))).name(),k.get(1)));
            }
            p.put("keys",keys);
        }
        return p;
    }
    Map<String,Object> normalizeOrder(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,normalizeOrder(Json.map(p.get(k))));
        if(op(p).equals("sort")&&op(child(p)).equals("project")) {
            Map<String,Object>pr=child(p);
            List<String>c=Execution.strings(pr.get("columns"));
            List<String>a=pr.containsKey("aliases")?Execution.strings(pr.get("aliases")):c;
            Set<String>have=new HashSet<>(a);
            boolean missing=false;
            for(Object x:Json.list(p.get("keys")))if(!have.contains(Json.str(Json.list(x).get(0))))missing=true;
            if(missing) {
                List<Object>keys=new ArrayList<>();
                for(Object x:Json.list(p.get("keys"))) {
                    List<Object>k=Json.list(x);
                    String n=Json.str(k.get(0));
                    int i=a.indexOf(n);
                    keys.add(List.of(i<0?n:c.get(i),k.get(1)));
                }
                Map<String,Object>n=obj("op","sort","keys",keys,"child",child(pr));
                pr.put("child",n);
                return pr;
            }
        }
        return p;
    }
    void collect(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))collect(Json.map(p.get(k)));
        if(op(p).equals("scan")||op(p).equals("seqscan")) {
            Table t=store.table(Json.text(p,"table"));
            for(Col c:t.schema) {
                Map<String,Object>st=null;
                if(t.statistics!=null)st=Json.map(Json.map(t.statistics.get("columns")).get(c.name()));
                if(st==null)st=obj("ndv",Math.max(1,Math.min(t.tuples,10)),"hist",List.of());
                columns.put(t.name+"."+c.name(),st);
            }
        }
        else if(op(p).equals("rename")) {
            List<Col>old=schema(child(p));
            String to=Json.text(p,"to");
            for(Col c:old)if(columns.containsKey(c.name()))columns.put(to+"."+c.shortName(),columns.get(c.name()));
        }
        else if(op(p).equals("project")&&p.containsKey("aliases")) {
            List<String>old=Execution.strings(p.get("columns")),a=Execution.strings(p.get("aliases"));
            for(int i=0; i<old.size(); i++)if(columns.containsKey(old.get(i)))columns.put(a.get(i),columns.get(old.get(i)));
        }
    }
    Map<String,Object> rewrite(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,rewrite(Json.map(p.get(k))));
        if(op(p).equals("select")) {
            Cond c=condition(Json.text(p,"condition"));
            if(!disabled.contains(1)&&c.op.equals("and")) {
                Map<String,Object>v=child(p);
                for(Cond part:c.conjunctions())v=push(part,v);
                return v;
            }
            return push(c,child(p));
        }
        if(op(p).equals("join")) {
            Cond c=condition(Json.text(p,"condition"));
            if(c.op.equals("and")&&!disabled.contains(1)) {
                Map<String,Object>v=obj("op","cross","left",left(p),"right",right(p));
                for(Cond part:c.conjunctions())v=push(part,v);
                return v;
            }
        }
        return p;
    }
    Map<String,Object> select(Cond c,Map<String,Object>p) {
        return obj("op","select","condition",c.text(),"child",p);
    }
    Map<String,Object> push(Cond c,Map<String,Object>p) {
        String o=op(p);
        Set<String>refs=c.refs();
        if(o.equals("select")&&!disabled.contains(2)) {
            p.put("child",push(c,child(p)));
            return p;
        }
        if(o.equals("join")||o.equals("cross")) {
            Set<String>l=names(left(p)),r=names(right(p));
            if(!disabled.contains(2)) {
                if(l.containsAll(refs)) {
                    p.put("left",push(c,left(p)));
                    return p;
                }
                if(r.containsAll(refs)) {
                    p.put("right",push(c,right(p)));
                    return p;
                }
            }
            if(o.equals("cross")&&!disabled.contains(3)&&c.equijoin(schema(left(p)),schema(right(p)))) {
                p.put("op","join");
                p.put("condition",c.text());
                return p;
            }
        }
        if(!disabled.contains(4)&&o.equals("rename")) {
            List<Col>old=schema(child(p));
            List<Col>ren=schema(p);
            Map<String,String>m=new HashMap<>();
            for(int i=0; i<old.size(); i++)m.put(ren.get(i).name(),old.get(i).name());
            p.put("child",push(c.rename(n->m.getOrDefault(n,n)),child(p)));
            return p;
        }
        if(!disabled.contains(4)&&(o.equals("union")||o.equals("union_all"))) {
            List<Col>l=schema(left(p)),r=schema(right(p));
            Map<String,String>m=new HashMap<>();
            for(int i=0; i<l.size(); i++)m.put(l.get(i).name(),r.get(i).name());
            p.put("left",push(c,left(p)));
            p.put("right",push(c.rename(n->m.getOrDefault(n,n)),right(p)));
            return p;
        }
        if(!disabled.contains(5)&&o.equals("group_by")&&!Execution.strings(p.get("keys")).isEmpty()&&new HashSet<>(Execution.strings(p.get("keys"))).containsAll(refs)) {
            p.put("child",push(c,child(p)));
            return p;
        }
        return select(c,p);
    }
    Map<String,Object> clean(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,clean(Json.map(p.get(k))));
        if(op(p).equals("project")&&!p.containsKey("aliases")&&Execution.strings(p.get("columns")).equals(schema(child(p)).stream().map(Col::name).toList()))return child(p);
        if((op(p).equals("filter")||op(p).equals("select"))&&op(child(p)).equals(op(p))) {
            Map<String,Object>c=child(p);
            p.put("condition",and(condition(Json.text(c,"condition")),condition(Json.text(p,"condition"))).text());
            p.put("child",child(c));
        }
        return p;
    }
    Map<String,Object> keep(Map<String,Object>p,Set<String>wanted) {
        List<String>cols=new ArrayList<>();
        for(Col c:schema(p))if(wanted.contains(c.name()))cols.add(c.name());
        if(cols.size()==schema(p).size())return p;
        return obj("op","project","columns",cols,"child",p);
    }
    Map<String,Object> prune(Map<String,Object>p,Set<String>needed) {
        String o=op(p);
        if(o.equals("project")) {
            List<String>cols=Execution.strings(p.get("columns"));
            List<Col>output=schema(p);
            List<String>kept=new ArrayList<>(),aliases=new ArrayList<>();
            List<String>oldAliases=p.containsKey("aliases")?Execution.strings(p.get("aliases")):List.of();
            for(int i=0;i<cols.size();i++)if(needed.contains(output.get(i).name())) {
                kept.add(cols.get(i));
                if(p.containsKey("aliases"))aliases.add(oldAliases.get(i));
            }
            p.put("columns",kept);
            if(p.containsKey("aliases"))p.put("aliases",aliases);
            p.put("child",prune(child(p),new LinkedHashSet<>(kept)));
            return p;
        }
        if(o.endsWith("join")||o.equals("cross")) {
            Set<String>n=new LinkedHashSet<>(needed);
            if(p.containsKey("condition"))n.addAll(condition(Json.text(p,"condition")).refs());
            p.put("left",prune(left(p),n));
            p.put("right",prune(right(p),n));
            return keep(p,needed);
        }
        if(o.equals("filter")||o.equals("select")||o.equals("sort")||o.equals("limit")) {
            Set<String>n=new LinkedHashSet<>(needed);
            if(p.containsKey("condition"))n.addAll(condition(Json.text(p,"condition")).refs());
            if(o.equals("sort"))for(Object k:Json.list(p.get("keys")))n.add(Json.str(Json.list(k).get(0)));
            p.put("child",prune(child(p),n));
            return keep(p,needed);
        }
        if(o.equals("rename")) {
            List<Col>a=schema(p),b=schema(child(p));
            Set<String>n=new LinkedHashSet<>();
            for(int i=0; i<a.size(); i++)if(needed.contains(a.get(i).name()))n.add(b.get(i).name());
            p.put("child",prune(child(p),n));
            return keep(p,needed);
        }
        if(o.equals("group_by")) {
            Set<String>n=new LinkedHashSet<>(Execution.strings(p.get("keys")));
            for(Object a:Json.list(p.get("aggregates"))) {
                String col=Json.str(Json.list(a).get(1));
                if(!col.equals("*"))n.add(col);
            }
            p.put("child",prune(child(p),n));
            return keep(p,needed);
        }
        // Removing columns before duplicate elimination changes tuple identity.
        if(o.equals("distinct")||o.equals("union")||o.equals("intersect")||o.equals("except"))return keep(p,needed);
        if(o.equals("union_all")) {
            List<Col>a=schema(left(p)),b=schema(right(p));
            Set<String>r=new LinkedHashSet<>();
            for(int i=0; i<a.size(); i++)if(needed.contains(a.get(i).name()))r.add(b.get(i).name());
            p.put("left",prune(left(p),needed));
            p.put("right",prune(right(p),r));
            return p;
        }
        return keep(p,needed);
    }
    record Estimate(double rows,double pages,double width,double cost) {
    }
    static double number(Object x,double d) {
        return x instanceof Number?((Number)x).doubleValue():d;
    }
    double ndv(String c,double rows) {
        return Math.max(1,Math.min(rows,number(columns.getOrDefault(c,Map.of()).get("ndv"),10)));
    }
    public static double sortCost(double m,int b) {
        m=Math.max(1,m);
        double runs=Math.ceil(m/b);
        int passes=1;
        while(runs>1) {
            runs=Math.ceil(runs/(b-1));
            passes++;
        }
        return 2*m*(passes-1)+m;
    }
    double selectivity(Cond c,double rows) {
        if(c.op.equals("and"))return selectivity(c.left,rows)*selectivity(c.right,rows);
        if(c.op.equals("or")) {
            double a=selectivity(c.left,rows),b=selectivity(c.right,rows);
            return a+b-a*b;
        }
        if(c.op.equals("not"))return 1-selectivity(c.left,rows);
        if(c.a.name()!=null&&c.b.name()!=null)return c.op.equals("=")?1/Math.max(ndv(c.a.name(),rows),ndv(c.b.name(),rows)):0.1;
        Arg col=c.a.name()!=null?c.a:c.b,lit=col==c.a?c.b:c.a;
        if(col.name()==null)return c.test(new Object[0],List.of())?1:0;
        String op=c.op;
        if(col==c.b)op=switch(op) {
            case "<"->">";
            case ">"->"<";
            case "<="->">=";
            case ">="->"<=";
            default->op;
        }
        ;
        Map<String,Object>st=columns.getOrDefault(col.name(),Map.of());
        Object v=lit.literal();
        double eq=1/ndv(col.name(),rows),less=1.0/3,greater=1.0/3;
        List<Object>hist=st.containsKey("hist")?Json.list(st.get("hist")):List.of();
        if(!hist.isEmpty()) {
            double total=0,e=0,l=0,g=0;
            for(Object h:hist) {
                Map<String,Object>b=Json.map(h);
                double count=number(b.get("count"),0);
                total+=count;
                Object lo=b.get("min"),hi=b.get("max");
                int cl=cmp(v,lo),ch=cmp(v,hi);
                if(cl<0) {
                    g+=count;
                    continue;
                }
                if(ch>0) {
                    l+=count;
                    continue;
                }
                double equality=count/Math.max(1,number(b.get("ndv"),1));
                e+=equality;
                double fraction;
                if(cmp(lo,hi)==0)continue;
                else if(v instanceof Number)fraction=(((Number)v).doubleValue()-((Number)lo).doubleValue())/(((Number)hi).doubleValue()-((Number)lo).doubleValue());
                else fraction=cl==0?0:ch==0?1:0.5;
                l+=count*Math.max(0,Math.min(1,fraction));
                g+=count*(1-Math.max(0,Math.min(1,fraction)));
            }
            if(total>0) {
                eq=e/total;
                less=l/total;
                greater=g/total;
            }
        }
        else if(st.get("min") instanceof Number&&st.get("max") instanceof Number&&v instanceof Number) {
            double lo=number(st.get("min"),0),hi=number(st.get("max"),1);
            less=hi==lo?(((Number)v).doubleValue()>lo?1:0):(((Number)v).doubleValue()-lo)/(hi-lo);
            greater=1-less;
        }
        double answer=switch(op) {
            case "="->eq;
            case "!=","<>"->1-eq;
            case "<"->less;
            case ">"->greater;
            case "<="->less+eq;
            default->greater+eq;
        }
        ;
        return Math.max(0,Math.min(1,answer));
    }
    Estimate estimate(Map<String,Object>p) {
        String o=op(p);
        if(o.equals("seqscan")||o.equals("scan")) {
            Table t=store.table(Json.text(p,"table"));
            double rows=Math.max(1,t.statistics==null?t.tuples:number(t.statistics.get("n_tuples"),t.tuples)),pages=Math.max(1,t.statistics==null?t.pages:number(t.statistics.get("n_pages"),t.pages)),w=t.statistics==null?width(t.schema):number(t.statistics.get("width"),width(t.schema));
            return new Estimate(rows,pages,w,pages);
        }
        if(p.containsKey("left")) {
            Estimate l=estimate(left(p)),r=estimate(right(p));
            if(o.contains("join")||o.equals("cross")||o.equals("join")) {
                double sel=p.containsKey("condition")?selectivity(condition(Json.text(p,"condition")),Math.max(l.rows,r.rows)):1;
                double rows=Math.max(1,Math.ceil(l.rows*r.rows*sel)),w=l.width+r.width;
                double cost=joinPlanCost(o,left(p),right(p),l,r);
                return new Estimate(rows,pages(rows,w),w,cost);
            }
            double rows=o.equals("union_all")?l.rows+r.rows:o.equals("union")?Math.max(l.rows,r.rows):Math.min(l.rows,r.rows);
            double cost=l.cost+r.cost+(o.equals("union_all")?0:sortCost(l.pages+r.pages,frames));
            return new Estimate(rows,pages(rows,l.width),l.width,cost);
        }
        Estimate c=estimate(child(p));
        double rows=c.rows,w=c.width,cost=c.cost;
        if(o.equals("filter")||o.equals("select"))rows=Math.max(1,Math.ceil(rows*selectivity(condition(Json.text(p,"condition")),rows)));
        if(o.equals("project")) {
            double old=width(schema(child(p)));
            w=old==0?0:c.width*width(schema(p))/old;
        }
        if(o.equals("limit"))rows=Math.min(rows,Json.integer(p.get("n")));
        if(o.equals("sort")||o.equals("distinct"))cost+=sortCost(c.pages,frames);
        if(o.equals("distinct"))rows=Math.max(1,Math.ceil(rows*.7));
        if(o.equals("group_by")) {
            rows=1;
            for(String k:Execution.strings(p.get("keys")))rows=Math.min(c.rows,rows*ndv(k,c.rows));
            w=width(schema(p));
            cost+=sortCost(c.pages,frames);
        }
        return new Estimate(rows,pages(rows,w),w,cost);
    }
    static double pages(double rows,double width) {
        return Math.max(1,Math.ceil(rows*width/PAGE));
    }
    double pipelineExtra(Map<String,Object>p,Estimate e) {
        String o=op(p);
        if(scanPipeline(p))return Math.max(0,e.cost-e.pages);
        if(Set.of("project","filter","rename","limit").contains(o)) {
            Estimate c=estimate(child(p));
            return pipelineExtra(child(p),c)+Math.max(0,c.pages-e.pages);
        }
        return e.cost;
    }
    boolean scanPipeline(Map<String,Object>p) {
        if(Set.of("seqscan","scan").contains(op(p)))return true;
        return Set.of("project","filter","select","rename","limit").contains(op(p))&&scanPipeline(child(p));
    }
    double joinPlanCost(String algorithm,Map<String,Object>l,Map<String,Object>r,Estimate le,Estimate re) {
        double repeats=algorithm.equals("nested_loop_join")&&scanPipeline(l)&&scanPipeline(r)?Math.ceil(le.pages/(frames-2)):1;
        return joinCost(algorithm,le.pages,re.pages)+pipelineExtra(l,le)+repeats*pipelineExtra(r,re);
    }
    double joinCost(String o,double m,double n) {
        return switch(o) {
            case "hash_join"->3*(m+n);
            case "sort_merge_join"->sortCost(m,frames)+sortCost(n,frames)+m+n;
            default->m+Math.ceil(m/(frames-2))*n;
        }
        ;
    }
    void annotate(Map<String,Object>p) {
        for(String k:List.of("child","left","right"))if(p.containsKey(k))annotate(Json.map(p.get(k)));
        Estimate e=estimate(p);
        p.put("est_rows",e.rows);
        p.put("est_pages",e.pages);
        p.put("est_width",e.width);
        p.put("est_cost",e.cost);
    }
    Map<String,Object> physical(Map<String,Object>p) {
        if(op(p).equals("join")||op(p).equals("cross"))return enumerate(p);
        for(String k:List.of("child","left","right"))if(p.containsKey(k))p.put(k,physical(Json.map(p.get(k))));
        switch(op(p)) {
            case "scan":p.put("op","seqscan");
            break;
            case "select":p.put("op","filter");
            break;
            case "distinct","group_by":p.put("mode","sort");
            break;
        }
        return p;
    }
    void flatten(Map<String,Object>p,List<Map<String,Object>>leaves,List<Cond>predicates) {
        if(op(p).equals("join")||op(p).equals("cross")) {
            flatten(left(p),leaves,predicates);
            flatten(right(p),leaves,predicates);
            if(p.containsKey("condition"))predicates.addAll(condition(Json.text(p,"condition")).conjunctions());
        }
        else leaves.add(p);
    }
    record Best(Map<String,Object>plan,double cost) {
    }
    Map<String,Object> enumerate(Map<String,Object>p) {
        List<Col>desired=schema(p);
        List<Map<String,Object>>leaves=new ArrayList<>();
        List<Cond>predicates=new ArrayList<>();
        flatten(p,leaves,predicates);
        int n=leaves.size();
        if(n>6) {
            Map<String,Object>l=physical(left(p)),r=physical(right(p));
            return choose(l,r,p.containsKey("condition")?condition(Json.text(p,"condition")):condition("1 = 1"));
        }
        Best[]best=new Best[1<<n];
        List<Set<String>>cols=new ArrayList<>();
        for(int i=0; i<n; i++) {
            Map<String,Object>l=physical(leaves.get(i));
            if(!disabled.contains(6))l=prune(l,names(l));
            cols.add(names(l));
            best[1<<i]=new Best(l,estimate(l).cost);
        }
        // Constants and one-input ON predicates are not join edges. Apply them
        // once at a leaf instead of silently losing them in the DP loop.
        List<Cond>edges=new ArrayList<>();
        for(Cond c:predicates) {
            int target=-1;
            for(int i=0;i<n;i++)if(cols.get(i).containsAll(c.refs())) {
                target=i;
                break;
            }
            if(target<0)edges.add(c);
            else {
                Map<String,Object>leaf=obj("op","filter","condition",c.text(),"child",best[1<<target].plan);
                best[1<<target]=new Best(leaf,estimate(leaf).cost);
            }
        }
        predicates=edges;
        for(int i=0;i<n;i++)dp.add(obj("subset",List.of(i),"plan",copy(best[1<<i].plan),"cost",best[1<<i].cost));
        // A multi-relation predicate can connect the graph without being
        // evaluable on any pair. Such graphs need predicate-free subsets.
        boolean binaryPredicates=true;
        for(Cond c:predicates) {
            int touched=0;
            for(Set<String>leaf:cols)if(!Collections.disjoint(leaf,c.refs()))touched++;
            if(touched>2)binaryPredicates=false;
        }
        boolean connected=binaryPredicates&&connected(cols,predicates);
        for(int size=2; size<=n; size++)for(int mask=1; mask<best.length; mask++)if(Integer.bitCount(mask)==size) {
            Best winner=null;
            boolean foundEdge=false;
            for(int i=0; i<n; i++)if((mask&(1<<i))!=0) {
                int other=mask^(1<<i);
                if(best[other]==null)continue;
                Set<String>have=new HashSet<>();
                for(int j=0; j<n; j++)if((other&(1<<j))!=0)have.addAll(cols.get(j));
                Set<String>union=new HashSet<>(have);
                union.addAll(cols.get(i));
                Cond cond=null;
                for(Cond c:predicates)if(union.containsAll(c.refs())&&!Collections.disjoint(have,c.refs())&&!Collections.disjoint(cols.get(i),c.refs()))cond=and(cond,c);
                boolean edge=cond!=null;
                if(!edge&&(connected||foundEdge))continue;
                if(edge&&!foundEdge) {
                    winner=null;
                    foundEdge=true;
                }
                Map<String,Object>candidate=choose(best[other].plan,best[1<<i].plan,cond==null?condition("1 = 1"):cond);
                double cost=estimate(candidate).cost;
                if(winner==null||cost<winner.cost)winner=new Best(candidate,cost);
            }
            best[mask]=winner;
            List<Integer>subset=new ArrayList<>();
            for(int i=0; i<n; i++)if((mask&(1<<i))!=0)subset.add(i);
            dp.add(obj("subset",subset,"cost",winner==null?null:winner.cost,"plan",winner==null?"no predicate, skipped":copy(winner.plan)));
        }
        Best result=best[best.length-1];
        if(result==null)throw new IllegalArgumentException("could not enumerate join graph");
        Map<String,Object>out=result.plan;
        List<String>order=desired.stream().map(Col::name).toList();
        if(!order.equals(schema(out).stream().map(Col::name).toList()))out=obj("op","project","columns",order,"child",out);
        return out;
    }
    boolean connected(List<Set<String>>leaves,List<Cond>predicates) {
        Set<Integer>s=new HashSet<>();
        s.add(0);
        boolean change=true;
        while(change) {
            change=false;
            for(Cond c:predicates) {
                boolean touches=false;
                for(int i:s)if(!Collections.disjoint(leaves.get(i),c.refs()))touches=true;
                if(touches)for(int i=0; i<leaves.size(); i++)if(!Collections.disjoint(leaves.get(i),c.refs())&&s.add(i))change=true;
            }
        }
        return s.size()==leaves.size();
    }
    Map<String,Object> choose(Map<String,Object>l,Map<String,Object>r,Cond cond) {
        Cond eq=null,residual=null;
        List<Col>ls=schema(l),rs=schema(r);
        for(Cond c:cond.conjunctions())if(eq==null&&c.equijoin(ls,rs))eq=c;
        else residual=and(residual,c);
        Estimate le=estimate(l),re=estimate(r);
        String algorithm="nested_loop_join";
        double cost=joinPlanCost(algorithm,l,r,le,re);
        if(eq!=null) {
            for(String a:List.of("hash_join","sort_merge_join")) {
                double v=joinPlanCost(a,l,r,le,re);
                if(v<cost) {
                    cost=v;
                    algorithm=a;
                }
            }
        }
        if(algorithm.equals("nested_loop_join"))return obj("op",algorithm,"condition",cond.text(),"left",l,"right",r);
        Map<String,Object>p=obj("op",algorithm,"condition",eq.text(),"left",l,"right",r);
        if(residual!=null)p=obj("op","filter","condition",residual.text(),"child",p);
        return p;
    }
    public static Map<String,Object> analyze(Store store,String name,int buckets)throws IOException {
        if(buckets<1)throw new IllegalArgumentException("buckets must be positive");
        Table t=store.table(name);
        Meter m=new Meter();
        Temp raw=store.temp(t.schema,m);
        long rows=0,bytes=0;
        try(HeapScan scan=store.heap(name).scan(m)) {
            Object[]r;
            while((r=scan.next())!=null) {
                raw.add(r);
                rows++;
                bytes+=encode(t.schema,r).length;
            }
        }
        Map<String,Object>cols=new LinkedHashMap<>();
        try {
            for(int i=0; i<t.schema.size(); i++) {
                Col col=t.schema.get(i);
                Execution.Op source=new Execution.Source(store,raw,new Meter());
                Execution.Sort sort=new Execution.Sort(store,obj("op","sort","keys",List.of(List.of(col.name(),"asc"))),source);
                List<Object>hist=new ArrayList<>();
                Object min=null,max=null,previous=null,bmin=null,bmax=null;
                long ndv=0,bndv=0,bcount=0,seen=0;
                long target=Math.max(1,(rows+buckets-1)/buckets);
                sort.open();
                try {
                    Object[]r;
                    while((r=sort.next())!=null) {
                        Object v=r[i];
                        if(min==null)min=v;
                        max=v;
                        if(previous==null||cmp(previous,v)!=0)ndv++;
                        if(bcount==0)bmin=v;
                        if(bcount==0||cmp(bmax,v)!=0)bndv++;
                        bmax=v;
                        previous=v;
                        bcount++;
                        seen++;
                        if(seen>=Math.ceil((hist.size()+1)*(double)rows/Math.min((long)buckets,rows))||seen==rows) {
                            hist.add(obj("min",bmin,"max",bmax,"count",bcount,"ndv",bndv));
                            bcount=bndv=0;
                        }
                    }
                }
                finally {
                    sort.close();
                }
                cols.put(col.name(),obj("ndv",ndv,"min",min,"max",max,"hist",hist));
            }
        }
        finally {
            raw.close();
        }
        Map<String,Object>stats=obj("n_tuples",rows,"n_pages",t.pages,"width",rows==0?0:(double)bytes/rows,"buckets",buckets,"columns",cols);
        t.statistics=stats;
        store.changed=true;
        store.saveCatalog();
        return stats;
    }
    public static void explain(Map<String,Object>p,int depth,Appendable out)throws IOException {
        out.append("  ".repeat(depth)).append(op(p));
        if(p.containsKey("table"))out.append(" ").append(Json.text(p,"table"));
        if(p.containsKey("condition"))out.append(" (").append(Json.text(p,"condition")).append(")");
        out.append(" est_rows=").append(String.valueOf(p.get("est_rows"))).append(" est_cost=").append(String.valueOf(p.get("est_cost"))).append('\n');
        for(String k:List.of("child","left","right"))if(p.containsKey(k))explain(Json.map(p.get(k)),depth+1,out);
    }
}
