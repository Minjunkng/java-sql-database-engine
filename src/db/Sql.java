package db;
import java.util.*;
import static db.Data.*;
import static db.Syntax.*;
import db.Syntax.Error;
import static db.Json.obj;
/** Catalog-independent recursive descent followed by scoped semantic analysis. */
public final class Sql {
    private Sql() {
    }
    public interface Statement {
    }
    public record Create(String name,List<Col> columns,Token token) implements Statement {
    }
    public record Insert(String name,Object[] values,Token token) implements Statement {
    }
    public interface Query extends Statement {
    }
    public record SetQuery(String op,Query left,Query right,Token token) implements Query {
    }
    public record Item(Arg arg,String alias) {
    }
    public record From(String table,Query subquery,String alias,String kind,Cond condition,Token token) {
    }
    public record Order(String name,String direction,Token token) {
    }
    public record Select(boolean distinct,boolean star,List<Item> items,List<From> from,Cond where,List<String> groups,Cond having,List<Order> order,Integer limit,Token token) implements Query {
    }
    static final Set<String> RESERVED=Set.of("WHERE","GROUP","HAVING","ORDER","LIMIT","JOIN","ON","INNER","UNION","INTERSECT","EXCEPT","ASC","DESC","AND","OR","FROM","AS","SELECT");
    public static final class Parser extends Syntax.Parser {
        public Parser(String s) {
            super(s);
        }
        public List<Statement> parse() {
            List<Statement>s=new ArrayList<>();
            while(!is("end")) {
                if(take(";"))continue;
                s.add(statement());
                if(!is("end"))need(";");
            }
            return s;
        }
        Statement statement() {
            Token t=now();
            if(take("CREATE")) {
                need("TABLE");
                String n=name();
                need("(");
                List<Col>c=new ArrayList<>();
                do {
                    String col=name();
                    if(take("INT"))c.add(new Col(col,"INT",0));
                    else {
                        need("VARCHAR");
                        need("(");
                        int k=integer();
                        need(")");
                        try {
                            c.add(new Col(col,"VARCHAR",k));
                        }
                        catch(IllegalArgumentException e) {
                            throw new Error("type",e.getMessage(),t);
                        }
                    }
                }
                while(take(","));
                need(")");
                return new Create(n,c,t);
            }
            if(take("INSERT")) {
                need("INTO");
                String n=name();
                need("VALUES");
                need("(");
                List<Object>v=new ArrayList<>();
                do {
                    Arg a=arg();
                    if(a.name()!=null||a.function()!=null)throw new Error("syntax","INSERT requires literals",a.token());
                    v.add(a.literal());
                }
                while(take(","));
                need(")");
                return new Insert(n,v.toArray(),t);
            }
            return query();
        }
        Query query() {
            Query q=block();
            while(is("UNION")||is("INTERSECT")||is("EXCEPT")) {
                Token t=now();
                at++;
                String op=t.text().toLowerCase(Locale.ROOT);
                if(op.equals("union")&&take("ALL"))op="union_all";
                q=new SetQuery(op,q,block(),t);
            }
            return q;
        }
        Query block() {
            if(take("(")) {
                Query q=query();
                need(")");
                return q;
            }
            Token t=need("SELECT");
            boolean d=take("DISTINCT"),star=take("*");
            List<Item>items=new ArrayList<>();
            if(!star) {
                do {
                    Arg a=arg();
                    if(a.literal()!=null)throw new Error("syntax","select item must be column or aggregate",a.token());
                    String alias=take("AS")?name():null;
                    items.add(new Item(a,alias));
                }
                while(take(","));
            }
            need("FROM");
            List<From>from=new ArrayList<>();
            from.add(table("first"));
            while(true) {
                if(take(","))from.add(table("cross"));
                else if(take("JOIN")) {
                    From f=table("join");
                    need("ON");
                    Cond c=condition();
                    from.add(new From(f.table,f.subquery,f.alias,"join",c,f.token));
                }
                else break;
            }
            Cond w=take("WHERE")?condition():null;
            List<String>g=null;
            if(take("GROUP")) {
                need("BY");
                g=columns();
            }
            Cond h=take("HAVING")?condition():null;
            if(h!=null&&g==null)throw new Error("aggregate","HAVING requires GROUP BY in this subset",t);
            List<Order>o=new ArrayList<>();
            if(take("ORDER")) {
                need("BY");
                do {
                    Token ot=now();
                    String n=column(),dir=take("DESC")?"desc":take("ASC")?"asc":"asc";
                    o.add(new Order(n,dir,ot));
                }
                while(take(","));
            }
            Integer lim=null;
            if(take("LIMIT")) {
                lim=integer();
                if(lim<0)throw new Error("syntax","LIMIT must be nonnegative",t);
            }
            return new Select(d,star,items,from,w,g,h,o,lim,t);
        }
        List<String> columns() {
            List<String>c=new ArrayList<>();
            do {
                c.add(column());
            }
            while(take(","));
            return c;
        }
        From table(String kind) {
            Token t=now();
            String n=null,alias=null;
            Query sub=null;
            if(take("(")) {
                sub=query();
                need(")");
                need("AS");
                alias=name();
            }
            else {
                n=name();
                if(take("AS"))alias=name();
                else if(is("word")&&!RESERVED.contains(now().text().toUpperCase(Locale.ROOT)))alias=name();
            }
            return new From(n,sub,alias,kind,null,t);
        }
    }
    public record Result(Map<String,Object>plan,List<Col>schema) {
    }
    static final class Scope {
        final LinkedHashMap<String,List<Col>> entries=new LinkedHashMap<>();
        List<Col> columns() {
            List<Col>c=new ArrayList<>();
            for(List<Col>s:entries.values())c.addAll(s);
            return c;
        }
        String resolve(String name,Token t) {
            int dot=name.indexOf('.');
            if(dot>=0) {
                String a=name.substring(0,dot);
                if(!entries.containsKey(a))throw new Error("name","unknown table or alias '"+a+"'",t);
                for(Col c:entries.get(a))if(c.name().equals(name))return name;
                throw new Error("name","unknown column '"+name+"'",t);
            }
            List<String>m=new ArrayList<>();
            for(List<Col>s:entries.values())for(Col c:s)if(c.shortName().equals(name))m.add(c.name());
            if(m.isEmpty())throw new Error("name","unknown column '"+name+"'",t);
            if(m.size()>1)throw new Error("ambiguity","column '"+name+"' matches "+String.join(", ",m),t);
            return m.get(0);
        }
    }
    public static Result compile(Query q,Storage.Store store) {
        if(q instanceof SetQuery x) {
            Result l=compile(x.left,store),r=compile(x.right,store);
            try {
                compatible(l.schema,r.schema);
            }
            catch(IllegalArgumentException e) {
                throw new Error("schema",e.getMessage(),x.token);
            }
            List<Col>merged=new ArrayList<>();
            for(int i=0; i<l.schema.size(); i++) {
                Col a=l.schema.get(i),b=r.schema.get(i);
                merged.add(new Col(a.name(),a.type(),Math.max(a.length(),b.length())));
            }
            return new Result(obj("op",x.op,"left",l.plan,"right",r.plan),merged);
        }
        Select x=(Select)q;
        Scope scope=new Scope();
        Map<String,Object>plan=null;
        for(From f:x.from) {
            Result r;
            if(f.subquery!=null)r=compile(f.subquery,store);
            else {
                Storage.Table table;
                try {
                    table=store.table(f.table);
                }
                catch(IllegalArgumentException e) {
                    throw new Error("name",e.getMessage(),f.token);
                }
                r=new Result(obj("op","scan","table",f.table),table.schema.stream().map(c->c.named(f.table+"."+c.name())).toList());
            }
            String alias=f.alias!=null?f.alias:f.table;
            if(scope.entries.containsKey(alias))throw new Error("name","duplicate alias '"+alias+"'",f.token);
            if(f.alias!=null) {
                r=new Result(obj("op","rename","to",f.alias,"child",r.plan),r.schema.stream().map(c->c.named(f.alias+"."+c.shortName())).toList());
                try {
                    unique(r.schema);
                }
                catch(IllegalArgumentException e) {
                    throw new Error("schema",e.getMessage(),f.token);
                }
            }
            scope.entries.put(alias,r.schema);
            if(plan==null)plan=r.plan;
            else if(f.kind.equals("join")) {
                Cond c=resolve(f.condition,scope,false);
                check(c,scope.columns());
                plan=obj("op","join","condition",c.text(),"left",plan,"right",r.plan);
            }
            else plan=obj("op","cross","left",plan,"right",r.plan);
        }
        List<Col>base=scope.columns();
        if(x.where!=null) {
            Cond c=resolve(x.where,scope,false);
            check(c,base);
            plan=obj("op","select","condition",c.text(),"child",plan);
        }
        boolean grouped=x.groups!=null||x.items.stream().anyMatch(i->i.arg.function()!=null);
        List<String>groups=new ArrayList<>();
        if(x.groups!=null)for(String g:x.groups)groups.add(scope.resolve(g,x.token));
        List<Item>items=new ArrayList<>();
        if(x.star) {
            for(Col c:base)items.add(new Item(new Arg(c.name(),null,null,null,x.token),null));
        }
        else for(Item i:x.items)items.add(new Item(resolve(i.arg,scope,true),i.alias));
        LinkedHashMap<String,List<Object>>aggs=new LinkedHashMap<>();
        Map<String,String>aggNames=new LinkedHashMap<>();
        Map<String,String>outputAliases=new LinkedHashMap<>();
        for(Item i:items) {
            if(i.arg.function()!=null) {
                String signature=i.arg.text(),name=i.alias!=null?i.alias:Execution.aggregateName(i.arg.function(),i.arg.input());
                if(!aggNames.containsKey(signature)) {
                    aggNames.put(signature,name);
                    aggs.put(name,List.of(i.arg.function(),i.arg.input(),name));
                }
            }
            else if(grouped&&!groups.contains(i.arg.name()))throw new Error("aggregate","column "+i.arg.name()+" must appear in GROUP BY",i.arg.token());
        }
        Cond having=x.having==null?null:x.having.map(a-> {
            if(a.function()!=null) {
                Arg b=resolve(a,scope,true);
                String sig=b.text();
                if(!aggNames.containsKey(sig)) {
                    String n=Execution.aggregateName(b.function(),b.input());
                    aggNames.put(sig,n);
                    aggs.put(n,List.of(b.function(),b.input(),n));
                }
                return new Arg(aggNames.get(sig),null,null,null,a.token());
            }
            if(a.name()!=null) {
                String n=scope.resolve(a.name(),a.token());
                if(!groups.contains(n))throw new Error("aggregate","HAVING column "+n+" is not grouped",a.token());
                return new Arg(n,null,null,null,a.token());
            }
            return a;
        }
        );
        List<Col>available=base;
        if(grouped) {
            List<Col>out=new ArrayList<>();
            for(String g:groups)out.add(base.get(index(base,g)));
            for(List<Object>a:aggs.values()) {
                String f=(String)a.get(0),n=(String)a.get(1);
                Col c=n.equals("*")?new Col("*","INT",0):base.get(index(base,n));
                if((f.equals("sum")||f.equals("avg"))&&!c.type().equals("INT"))throw new Error("type",f+" requires INT",x.token);
                out.add(new Col((String)a.get(2),f.equals("count")?"INT":f.equals("sum")?"BIGINT":f.equals("avg")?"REAL":c.type(),c.length()));
            }
            plan=obj("op","group_by","keys",groups,"aggregates",new ArrayList<>(aggs.values()),"child",plan);
            available=out;
        }
        if(having!=null) {
            check(having,available);
            plan=obj("op","select","condition",having.text(),"child",plan);
        }
        List<String>cols=new ArrayList<>(),aliases=new ArrayList<>();
        List<Col>out=new ArrayList<>();
        for(Item i:items) {
            String n=i.arg.function()!=null?aggNames.get(i.arg.text()):i.arg.name();
            String alias=i.alias!=null?i.alias:n;
            cols.add(n);
            aliases.add(alias);
            out.add(available.get(index(available,n)).named(alias));
            if(i.alias!=null) {
                if(outputAliases.put(i.alias,alias)!=null)throw new Error("schema","duplicate output alias "+i.alias,x.token);
            }
        }
        try {
            unique(out);
        }
        catch(IllegalArgumentException e) {
            throw new Error("schema",e.getMessage(),x.token);
        }
        plan=obj("op","project","columns",cols,"child",plan);
        if(!cols.equals(aliases))plan.put("aliases",aliases);
        // DISTINCT of grouping keys is redundant only when every grouping key is
        // retained. A projection of aggregates alone can introduce duplicates.
        if(x.distinct&&(!grouped||!cols.containsAll(groups)))plan=obj("op","distinct","child",plan);
        if(!x.order.isEmpty()) {
            List<Object>keys=new ArrayList<>();
            for(Order o:x.order) {
                String n=outputAliases.get(o.name);
                if(n==null) {
                    n=scope.resolve(o.name,o.token);
                    String source=n;
                    int i=cols.indexOf(n);
                    if(i>=0)n=aliases.get(i);
                    if(grouped&&!Syntax.contains(available,source))throw new Error("aggregate","ORDER BY column is not grouped: "+o.name,o.token);
                }
                keys.add(List.of(n,o.direction));
            }
            plan=obj("op","sort","keys",keys,"child",plan);
        }
        if(x.limit!=null)plan=obj("op","limit","n",x.limit,"child",plan);
        return new Result(plan,out);
    }
    static Arg resolve(Arg a,Scope s,boolean allowAgg) {
        if(a.function()!=null) {
            if(!allowAgg)throw new Error("aggregate","aggregate in WHERE or JOIN condition",a.token());
            if(a.input().equals("*")&&!a.function().equals("count"))throw new Error("aggregate","only COUNT accepts *",a.token());
            return new Arg(null,null,a.function(),a.input().equals("*")?"*":s.resolve(a.input(),a.token()),a.token());
        }
        return a.name()==null?a:new Arg(s.resolve(a.name(),a.token()),null,null,null,a.token());
    }
    static Cond resolve(Cond c,Scope s,boolean aggregate) {
        return c.map(a->resolve(a,s,aggregate));
    }
    static void check(Cond c,List<Col>s) {
        try {
            c.check(s);
        }
        catch(Syntax.Error e) {
            throw e;
        }
        catch(IllegalArgumentException e) {
            throw new Error("type",e.getMessage(),c.token);
        }
    }
    public static Object ast(Statement s) {
        if(s instanceof Create c)return obj("statement","create","name",c.name,"schema",schemaJson(c.columns));
        if(s instanceof Insert i)return obj("statement","insert","name",i.name,"values",i.values);
        if(s instanceof SetQuery q)return obj("op",q.op,"left",ast(q.left),"right",ast(q.right));
        Select q=(Select)s;
        return obj("statement","select","distinct",q.distinct,"select",q.star?List.of("*"):q.items.stream().map(i->obj("expression",i.arg.text(),"alias",i.alias)).toList(),"from",q.from.stream().map(f->obj("table",f.table,"subquery",f.subquery==null?null:ast(f.subquery),"alias",f.alias,"kind",f.kind,"condition",f.condition==null?null:f.condition.text())).toList(),"where",q.where==null?null:q.where.text(),"group_by",q.groups,"having",q.having==null?null:q.having.text(),"order_by",q.order.stream().map(o->List.of(o.name,o.direction)).toList(),"limit",q.limit);
    }
    public static void explainSyntax(Statement statement,int depth,Appendable out)throws java.io.IOException {
        String pad="  ".repeat(depth);
        if(statement instanceof SetQuery q) {
            out.append(pad).append(q.op.toUpperCase(Locale.ROOT)).append('\n');
            explainSyntax(q.left,depth+1,out);
            explainSyntax(q.right,depth+1,out);
            return;
        }
        if(statement instanceof Select q) {
            out.append(pad).append(q.distinct?"SELECT DISTINCT ":"SELECT ").append(q.star?"*":q.items.stream().map(i->i.arg.text()+(i.alias==null?"":" AS "+i.alias)).reduce((a,b)->a+", "+b).orElse("")).append('\n');
            for(From f:q.from) {
                out.append(pad).append("  ").append(f.kind.toUpperCase(Locale.ROOT)).append(" ").append(f.table==null?"SUBQUERY":f.table);
                if(f.alias!=null)out.append(" AS ").append(f.alias);
                if(f.condition!=null)out.append(" ON ").append(f.condition.text());
                out.append('\n');
                if(f.subquery!=null)explainSyntax(f.subquery,depth+2,out);
            }
            if(q.where!=null)out.append(pad).append("  WHERE ").append(q.where.text()).append('\n');
            if(q.groups!=null)out.append(pad).append("  GROUP BY ").append(String.join(", ",q.groups)).append('\n');
            if(q.having!=null)out.append(pad).append("  HAVING ").append(q.having.text()).append('\n');
            if(!q.order.isEmpty())out.append(pad).append("  ORDER BY ").append(q.order.toString()).append('\n');
            if(q.limit!=null)out.append(pad).append("  LIMIT ").append(q.limit.toString()).append('\n');
            return;
        }
        out.append(pad).append(Json.write(ast(statement))).append('\n');
    }
}
