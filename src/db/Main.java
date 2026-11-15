package db;
import java.io.*;
import java.util.*;
import static db.Data.*;
import static db.Storage.*;
import static db.Json.obj;
/** Standalone module commands and the integrated SQL shell. */
public final class Main {
    private Main() {
    }
    static final class Args {
        final Map<String,String> values=new HashMap<>();
        final List<String> words=new ArrayList<>();
        Args(String[]args) {
            for(int i=0; i<args.length; i++) {
                String a=args[i];
                if(a.startsWith("--")) {
                    if(Set.of("--json","--explain","--count-only","--no-opt","--help").contains(a))values.put(a,"true");
                    else {
                        if(i+1==args.length)throw new IllegalArgumentException("missing value for "+a);
                        values.put(a,args[++i]);
                    }
                }
                else words.add(a);
            }
        }
        String get(String n,String d) {
            return values.getOrDefault("--"+n,d);
        }
        String need(String n) {
            String v=get(n,null);
            if(v==null)throw new IllegalArgumentException("missing --"+n);
            return v;
        }
        int number(String n,int d) {
            try {
                return Integer.parseInt(get(n,""+d));
            }
            catch(NumberFormatException e) {
                throw new IllegalArgumentException("--"+n+" must be an integer");
            }
        }
        boolean has(String n) {
            return values.containsKey("--"+n);
        }
        String db() {
            return get("db",get("catalog","db"));
        }
    }
    public static void main(String[]args) {
        try {
            run(new Args(args));
        }
        catch(Exception e) {
            String m=e.getMessage();
            if(e instanceof Syntax.Error)System.err.println(m);
            else System.err.println("error: "+(m==null?e.getClass().getSimpleName():m));
            if(Boolean.getBoolean("db.debug"))e.printStackTrace(System.err);
            System.exit(1);
        }
    }
    static void run(Args a)throws Exception {
        if(a.words.isEmpty()||a.has("help")) {
            help();
            return;
        }
        String module=a.words.get(0),command=a.words.size()>1?a.words.get(1):"shell";
        switch(module) {
            case "storage":storage(command,a);
            break;
            case "exec":execute(command,a);
            break;
            case "sql":sql(command,a);
            break;
            case "opt":opt(command,a);
            break;
            case "database","shell":shell(a);
            break;
            default:throw new IllegalArgumentException("unknown module "+module);
        }
    }
    static void help() {
        System.out.println("Project 2 database (Java 17+)\n"+ "  storage create-table|load|scan|layout|trace|get|delete --db DIR ...\n"+ "  exec run|trace --db DIR --plan plan.json --frames B [--json] [--count-only]\n"+ "  sql parse --query SQL --explain\n  sql compile|check --db DIR --file q.sql [--json]\n"+ "  opt analyze --db DIR --table R [--buckets 20]\n  opt plan|explain|dp-table --db DIR --logical plan.json --frames B\n"+ "  database --db DIR [--file script.sql | --query SQL] [--frames B] [--count-only]\n"+ "Shell: SQL; EXPLAIN [ANALYZE] SELECT ...; ANALYZE R; SET frames = 8; LOAD R FROM 'r.csv';\n"+ "Optimizer experiments: --disable-rule 1..7, --no-opt.");
    }
    static void storage(String command,Args a)throws Exception {
        int b=a.number("frames",8);
        String policy=a.get("policy","lru");
        if(command.equals("trace")) {
            System.out.println(Json.write(Storage.trace(a.need("file"),b,policy,a.db())));
            return;
        }
        try(Store s=new Store(a.db(),b,policy)) {
            switch(command) {
                case "create-table": {
                    String n=a.need("name");
                    Syntax.Parser p=new Syntax.Parser("CREATE TABLE "+n+" ("+a.need("schema").replace(':',' ')+")");
                    Sql.Create c=(Sql.Create)new Sql.Parser(p.tokens.stream().filter(t->!t.kind().equals("end")).map(t->t.text()).reduce("",(x,y)->x+" "+y)).parse().get(0);
                    s.create(c.name(),c.columns());
                    System.out.println(Json.write(obj("table",n,"created",true)));
                    break;
                }
                case "load":System.out.println(Json.write(obj("table",a.need("table"),"loaded",s.load(a.need("table"),a.need("file")))));
                break;
                case "scan": {
                    Table t=s.table(a.need("table"));
                    int limit=a.number("limit",Integer.MAX_VALUE);
                    if(limit<0)throw new IllegalArgumentException("negative scan limit");
                    System.out.print("{\"table\":"+Json.write(t.name)+",\"schema\":"+Json.write(schemaJson(t.schema))+",\"rows\":[");
                    boolean first=true;
                    try(HeapScan scan=s.heap(t.name).scan(null)) {
                        for(int i=0; i<limit; i++) {
                            Object[]r=scan.next();
                            if(r==null)break;
                            if(!first)System.out.print(',');
                            first=false;
                            System.out.print(Json.write(r));
                        }
                    }
                    s.pool.flushAll();
                    System.out.println("],\"stats\":"+Json.write(s.pool.stats())+",\"memory\":"+Json.write(s.pool.memory())+"}");
                    break;
                }
                case "layout": {
                    s.table(a.need("table"));
                    Disk d=s.disk(a.need("table")+".db");
                    Frame f=s.pool.fetch(d,a.number("page",1),null);
                    List<Object>slots=new ArrayList<>();
                    for(int i=0; i<u16(f.data,4); i++)slots.add(obj("slot",i,"offset",u16(f.data,8+4*i),"length",u16(f.data,10+4*i)));
                    System.out.println(Json.write(obj("page_id",i32(f.data,0),"slot_count",u16(f.data,4),"free_end",u16(f.data,6),"free_space",free(f.data),"slots",slots)));
                    s.pool.unpin(f,false,null);
                    break;
                }
                case "get":System.out.println(Json.write(s.heap(a.need("table")).get(new RID(a.number("page",1),a.number("slot",0)))));
                break;
                case "delete":s.heap(a.need("table")).delete(new RID(a.number("page",1),a.number("slot",0)));
                s.saveCatalog();
                System.out.println("{\"deleted\":true}");
                break;
                default:throw new IllegalArgumentException("unknown storage command "+command);
            }
        }
    }
    static Map<String,Object> readPlan(String file)throws IOException {
        return Json.map(Json.parse(readText(file)));
    }
    static void execute(String command,Args a)throws Exception {
        if(!Set.of("run","trace").contains(command))throw new IllegalArgumentException("unknown exec command "+command);
        int b=a.number("frames",32);
        if(b<4)throw new IllegalArgumentException("execution requires at least 4 frames");
        try(Store s=new Store(a.db(),b,a.get("policy","lru"))) {
            executePlan(s,readPlan(a.need("plan")),command.equals("trace"),a.has("count-only"),false);
        }
    }
    static Map<String,Object> details(Map<String,Object>plan) {
        Map<String,Object>d=new LinkedHashMap<>();
        for(String k:List.of("actual_passes","initial_runs","partition_pages_left","partition_pages_right","overflow_partitions"))if(plan.containsKey(k))d.put(k,plan.get(k));
        return d;
    }
    static List<Object> operatorRows(Execution.Op root) {
        List<Object>r=new ArrayList<>();
        operatorRows(root,r,Collections.newSetFromMap(new IdentityHashMap<>()),"0");
        return r;
    }
    static void operatorRows(Execution.Op p,List<Object>r,Set<Execution.Op>seen,String path) {
        if(!seen.add(p))return;
        Map<String,Object>row=obj("path",path,"op",p.plan.get("op"),"estimated_rows",p.plan.get("est_rows"),"actual_rows",p.meter.tuples,"counters",p.counters(),"details",details(p.plan));
        double est=Optimizer.number(p.plan.get("est_rows"),Double.NaN);
        if(!Double.isNaN(est))row.put("q_error",p.meter.tuples==0?(est==0?1:"infinity"):est==0?"infinity":Math.max(est/p.meter.tuples,p.meter.tuples/est));
        r.add(row);
        for(int i=0; i<p.inputs.size(); i++)operatorRows(p.inputs.get(i),r,seen,path+"."+i);
    }
    static void executePlan(Store s,Map<String,Object>plan,boolean trace,boolean countOnly,boolean analyze)throws Exception {
        Execution.Op root=Execution.build(s,plan);
        long start=System.nanoTime(),rows=0;
        try {
            root.open();
            // A global aggregate can reject empty input on its first pull.
            // Resolve that failure before starting a streamed JSON response.
            Object[]r=root.next();
            if(!trace&&!countOnly)System.out.print("{\"schema\":"+Json.write(schemaJson(root.schema))+",\"rows\":[");
            while(r!=null) {
                if(!trace&&!countOnly) {
                    if(rows>0)System.out.print(',');
                    System.out.print(Json.write(r));
                }
                rows++;
                r=root.next();
            }
        }
        finally {
            root.close();
            s.pool.flushAll();
            s.pool.assertReleased();
        }
        if(trace) {
            Execution.trace(root,0,System.out);
            System.out.println("memory="+Json.write(s.pool.memory()));
            return;
        }
        String prefix=countOnly?"{\"schema\":"+Json.write(schemaJson(root.schema)): "]";
        if(countOnly)System.out.print(prefix);
        else System.out.print(prefix);
        System.out.print(",\"row_count\":"+rows+",\"totals\":"+Json.write(Execution.totals(root))+",\"memory\":"+Json.write(s.pool.memory())+",\"wall_ms\":"+((System.nanoTime()-start)/1e6));
        System.out.print(",\"operators\":"+Json.write(operatorRows(root)));
        System.out.println("}");
    }
    static String input(Args a)throws IOException {
        return a.has("query")?a.need("query"):readText(a.need("file"));
    }
    static void sql(String command,Args a)throws Exception {
        List<Sql.Statement>stmts=new Sql.Parser(input(a)).parse();
        if(command.equals("parse")) {
            Object tree=stmts.size()==1?Sql.ast(stmts.get(0)):stmts.stream().map(Sql::ast).toList();
            if(a.has("explain")) {
                for(Sql.Statement st:stmts)Sql.explainSyntax(st,0,System.out);
            }
            else System.out.println(Json.write(tree));
            return;
        }
        if(!command.equals("compile")&&!command.equals("check"))throw new IllegalArgumentException("unknown sql command "+command);
        try(Store s=new Store(a.db(),a.number("frames",8),"lru")) {
            List<Object>plans=new ArrayList<>();
            for(Sql.Statement st:stmts) {
                if(st instanceof Sql.Query q)plans.add(Sql.compile(q,s).plan());
                else if(st instanceof Sql.Create c) {
                    try {
                        s.checkCreateName(c.name());
                        Data.unique(c.columns());
                    }
                    catch(IllegalArgumentException e) {
                        throw new Syntax.Error("schema",e.getMessage(),c.token());
                    }
                    s.catalog.put(c.name(),new Table(c.name(),c.columns()));
                    plans.add(obj("op","create_table","table",c.name(),"schema",schemaJson(c.columns())));
                }
                else if(st instanceof Sql.Insert i) {
                    Table t;
                    try {
                        t=s.table(i.name());
                        encode(t.schema,i.values());
                    }
                    catch(IllegalArgumentException e) {
                        throw new Syntax.Error("type",e.getMessage(),i.token());
                    }
                    plans.add(obj("op","insert","table",i.name(),"values",i.values()));
                }
            }
            if(command.equals("compile"))System.out.println(Json.write(plans.size()==1?plans.get(0):plans));
        }
    }
    static void opt(String command,Args a)throws Exception {
        try(Store s=new Store(a.db(),a.number("frames",32),a.get("policy","lru"))) {
            if(command.equals("analyze")) {
                System.out.println(Json.write(Optimizer.analyze(s,a.need("table"),a.number("buckets",20))));
                return;
            }
            Optimizer o=new Optimizer(s,s.pool.capacity);
            if(a.has("disable-rule"))o.disabled.add(a.number("disable-rule",0));
            Map<String,Object>logical=readPlan(a.need("logical")),p=a.has("no-opt")?Optimizer.naive(logical):o.optimize(logical);
            switch(command) {
                case "plan":System.out.println(Json.write(p));
                break;
                case "explain":System.out.println("Logical input:");
                System.out.println(Json.write(logical));
                System.out.println("Physical plan:");
                Optimizer.explain(p,0,System.out);
                break;
                case "dp-table":System.out.println(Json.write(o.dp));
                break;
                default:throw new IllegalArgumentException("unknown opt command "+command);
            }
        }
    }
    static final class Session {
        final Args args;
        int frames;
        Session(Args a) {
            args=a;
            frames=a.number("frames",32);
        }
        void statement(String text)throws Exception {
            if(text.isBlank())return;
            Syntax.Parser p=new Syntax.Parser(text);
            if(p.is("end"))return;
            if(p.take("SET")) {
                p.need("frames");
                p.need("=");
                int n=p.integer();
                if(n<4)throw new IllegalArgumentException("frames must be >=4");
                frames=n;
                System.out.println(Json.write(obj("frames",frames)));
                return;
            }
            try(Store store=new Store(args.db(),frames,args.get("policy","lru"))) {
                if(p.take("ANALYZE")) {
                    System.out.println(Json.write(Optimizer.analyze(store,p.name(),args.number("buckets",20))));
                    return;
                }
                if(p.take("LOAD")) {
                    String n=p.name();
                    p.need("FROM");
                    String file=p.need("string").text();
                    System.out.println(Json.write(obj("loaded",store.load(n,file))));
                    return;
                }
                boolean explain=p.take("EXPLAIN"),analyze=explain&&p.take("ANALYZE");
                if(explain) {
                    Syntax.Token t=p.now();
                    int start=0,line=1;
                    while(start<text.length()&&line<t.line()) {
                        if(text.charAt(start++)=='\n')line++;
                    }
                    start+=t.column()-1;
                    text=text.substring(start);
                }
                List<Sql.Statement>stmts=new Sql.Parser(text).parse();
                for(Sql.Statement st:stmts) {
                    if(st instanceof Sql.Create c) {
                        try {
                            store.create(c.name(),c.columns());
                        }
                        catch(IllegalArgumentException e) {
                            throw new Syntax.Error("schema",e.getMessage(),c.token());
                        }
                        System.out.println(Json.write(obj("created",c.name())));
                    }
                    else if(st instanceof Sql.Insert i) {
                        try {
                            store.heap(i.name()).insert(i.values());
                        }
                        catch(IllegalArgumentException e) {
                            throw new Syntax.Error("type",e.getMessage(),i.token());
                        }
                        store.saveCatalog();
                        System.out.println("{\"inserted\":1}");
                    }
                    else {
                        Map<String,Object>logical=Sql.compile((Sql.Query)st,store).plan();
                        Optimizer optimizer=new Optimizer(store,frames);
                        if(args.has("disable-rule"))optimizer.disabled.add(args.number("disable-rule",0));
                        Map<String,Object>plan=args.has("no-opt")?Optimizer.naive(optimizer.normalizeOrder(logical)):optimizer.optimize(logical);
                        if(explain&&!analyze)Optimizer.explain(plan,0,System.out);
                        else executePlan(store,plan,false,args.has("count-only"),analyze);
                    }
                }
            }
        }
    }
    static void shell(Args a)throws Exception {
        Session s=new Session(a);
        if(a.has("query")||a.has("file")) {
            for(String stmt:statements(input(a)))s.statement(stmt);
            return;
        }
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in));
        boolean prompt=System.console()!=null;
        StringBuilder pending=new StringBuilder();
        while(true) {
            if(prompt)System.out.print(pending.length()==0?"db> ":"... ");
            String l=in.readLine();
            if(l==null) {
                if(!pending.toString().isBlank())s.statement(pending.toString());
                break;
            }
            if(pending.length()==0&&(l.equalsIgnoreCase("quit")||l.equalsIgnoreCase("exit")||l.equals("\\q")))break;
            pending.append(l).append('\n');
            List<String>parts=statements(pending.toString());
            if(terminated(pending.toString())) {
                for(String t:parts)try {
                    s.statement(t);
                }
                catch(Exception e) {
                    System.err.println(e.getMessage());
                }
                pending.setLength(0);
            }
        }
    }
    static boolean terminated(String s) {
        boolean quote=false,comment=false;
        char last=0;
        for(int i=0; i<s.length(); i++) {
            char c=s.charAt(i);
            if(comment) {
                if(c=='\n')comment=false;
                continue;
            }
            if(!quote&&c=='-'&&i+1<s.length()&&s.charAt(i+1)=='-') {
                comment=true;
                i++;
                continue;
            }
            if(c=='\'') {
                if(quote&&i+1<s.length()&&s.charAt(i+1)=='\'') {
                    i++;
                    continue;
                }
                quote=!quote;
            }
            if(!Character.isWhitespace(c))last=c;
        }
        return !quote&&last==';';
    }
    static List<String> statements(String s) {
        List<String>out=new ArrayList<>();
        boolean quote=false,comment=false;
        int start=0;
        for(int i=0; i<s.length(); i++) {
            char c=s.charAt(i);
            if(comment) {
                if(c=='\n')comment=false;
                continue;
            }
            if(!quote&&c=='-'&&i+1<s.length()&&s.charAt(i+1)=='-') {
                comment=true;
                i++;
                continue;
            }
            if(c=='\'') {
                if(quote&&i+1<s.length()&&s.charAt(i+1)=='\'') {
                    i++;
                    continue;
                }
                quote=!quote;
            }
            if(c==';'&&!quote) {
                out.add(s.substring(start,i));
                start=i+1;
            }
        }
        if(start<s.length()&&!s.substring(start).isBlank())out.add(s.substring(start));
        return out;
    }
}
