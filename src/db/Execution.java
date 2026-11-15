package db;
import java.io.*;
import java.math.*;
import java.util.*;
import static db.Data.*;
import static db.Storage.*;
/** Pull execution, with bounded working sets and disk-backed phase boundaries. */
public final class Execution {
    private Execution() {
    }
    public abstract static class Op implements AutoCloseable {
        public final Store store;
        public final Map<String,Object> plan;
        public List<Col> schema;
        public Meter meter;
        public final List<Op> children=new ArrayList<>();
        public final List<Op> inputs=new ArrayList<>();
        protected final List<Temp> owned=new ArrayList<>();
        long charged;
        boolean opened,closed;
        Op(Store s,Map<String,Object>p,List<Col>c) {
            this(s,p,c,new Meter());
        }
        Op(Store s,Map<String,Object>p,List<Col>c,Meter m) {
            store=s;
            plan=p;
            schema=c;
            meter=m;
        }
        public void open()throws IOException {
            opened=true;
        }
        protected abstract Object[] pull()throws IOException;
        public final Object[] next()throws IOException {
            if(!opened||closed)throw new IllegalStateException("operator is not open");
            Object[]r=pull();
            if(r!=null)meter.tuples++;
            return r;
        }
        void charge(long n)throws IOException {
            store.pool.reserveBytes(n);
            charged+=n;
        }
        void release(long n) {
            store.pool.releaseBytes(n);
            charged-=n;
        }
        void releaseAll() {
            if(charged!=0)release(charged);
        }
        Temp temp(List<Col>s)throws IOException {
            Temp t=store.temp(s,meter);
            owned.add(t);
            return t;
        }
        public void close()throws IOException {
            if(closed)return;
            closed=true;
            for(Op c:children)c.close();
            releaseAll();
            for(Temp t:owned)t.close();
        }
        void input(Op c) {
            children.add(c);
            inputs.add(c);
        }
        public Map<String,Object> counters() {
            return ownedCounters(this);
        }
    }
    static List<Col> concat(List<Col>a,List<Col>b) {
        List<Col>c=new ArrayList<>(a);
        c.addAll(b);
        unique(c);
        return c;
    }
    static List<String> strings(Object v) {
        return Json.list(v).stream().map(Json::str).toList();
    }
    static int[] positions(List<Col>s,List<String>n) {
        int[]a=new int[n.size()];
        for(int i=0; i<a.length; i++)a[i]=index(s,n.get(i));
        return a;
    }
    static Object[] pick(Object[]r,int[]p) {
        Object[]o=new Object[p.length];
        for(int i=0; i<p.length; i++)o[i]=r[p[i]];
        return o;
    }
    static List<Col> pickSchema(List<Col>s,int[]p) {
        List<Col>r=new ArrayList<>();
        for(int i:p)r.add(s.get(i));
        return r;
    }
    public static Op build(Store s,Map<String,Object>p) {
        String name=Json.text(p,"op");
        try {
            Op a=p.containsKey("child")?build(s,Json.map(p.get("child"))):null;
            Op l=p.containsKey("left")?build(s,Json.map(p.get("left"))):null,r=p.containsKey("right")?build(s,Json.map(p.get("right"))):null;
            Op result=switch(name) {
                case "seqscan"->new Scan(s,p);
                case "filter"->new Filter(s,p,required(a,"child"));
                case "project"->new Project(s,p,required(a,"child"));
                case "rename"->new Rename(s,p,required(a,"child"));
                case "limit"->new Limit(s,p,required(a,"child"));
                case "sort"->new Sort(s,p,required(a,"child"));
                case "distinct"->new Distinct(s,p,required(a,"child"));
                case "group_by"->new Group(s,p,required(a,"child"));
                case "nested_loop_join"->new BNL(s,p,required(l,"left"),required(r,"right"));
                case "hash_join"->new HashJoin(s,p,required(l,"left"),required(r,"right"));
                case "sort_merge_join"->new MergeJoin(s,p,required(l,"left"),required(r,"right"));
                case "union_all","union","intersect","except","intersect_all","except_all"->new SetOp(s,p,required(l,"left"),required(r,"right"));
                default->throw new IllegalArgumentException("unknown physical operator "+name);
            }
            ;
            return result;
        }
        catch(IllegalArgumentException ex) {
            throw new IllegalArgumentException("node "+name+": "+ex.getMessage(),ex);
        }
    }
    static Op required(Op op,String field) {
        if(op==null)throw new IllegalArgumentException("missing "+field);
        return op;
    }
    static String mode(Map<String,Object>p) {
        Object value=p.getOrDefault("mode","sort");
        if(!(value instanceof String))throw new IllegalArgumentException("field 'mode' must be a string: sort or hash");
        String m=(String)value;
        if(!m.equals("sort")&&!m.equals("hash"))throw new IllegalArgumentException("mode must be sort or hash");
        return m;
    }
    public static final class Scan extends Op {
        final Heap heap;
        HeapScan scan;
        Scan(Store s,Map<String,Object>p) {
            super(s,p,List.of());
            try {
                heap=s.heap(Json.text(p,"table"));
            }
            catch(IOException e) {
                throw new IllegalArgumentException(e.getMessage());
            }
            schema=heap.table.schema.stream().map(c->c.named(heap.table.name+"."+c.name())).toList();
        }
        public void open() {
            opened=true;
            scan=heap.scan(meter);
        }
        protected Object[] pull()throws IOException {
            return scan.next();
        }
        public void close()throws IOException {
            if(scan!=null)scan.close();
            super.close();
        }
    }
    static abstract class Unary extends Op {
        final Op child;
        Unary(Store s,Map<String,Object>p,Op c) {
            super(s,p,c.schema);
            child=c;
            input(c);
        }
        public void open()throws IOException {
            super.open();
            child.open();
        }
    }
    public static final class Filter extends Unary {
        final Syntax.Cond condition;
        Filter(Store s,Map<String,Object>p,Op c) {
            super(s,p,c);
            condition=Syntax.condition(Json.text(p,"condition"));
            condition.check(schema);
        }
        protected Object[] pull()throws IOException {
            Object[]r;
            while((r=child.next())!=null) {
                meter.comparisons++;
                if(condition.test(r,schema))return r;
            }
            return null;
        }
    }
    public static final class Project extends Unary {
        final int[] columns;
        Project(Store s,Map<String,Object>p,Op c) {
            super(s,p,c);
            columns=positions(c.schema,strings(p.get("columns")));
            schema=pickSchema(c.schema,columns);
            if(p.containsKey("aliases")) {
                List<Object>a=Json.list(p.get("aliases"));
                if(a.size()!=schema.size())throw new IllegalArgumentException("aliases length");
                List<Col>n=new ArrayList<>();
                for(int i=0; i<a.size(); i++)n.add(schema.get(i).named(Json.str(a.get(i))));
                schema=n;
            }
            unique(schema);
        }
        protected Object[] pull()throws IOException {
            Object[]r=child.next();
            return r==null?null:pick(r,columns);
        }
    }
    public static final class Rename extends Unary {
        Rename(Store s,Map<String,Object>p,Op c) {
            super(s,p,c);
            String to=Json.text(p,"to");
            schema=c.schema.stream().map(x->x.named(to+"."+x.shortName())).toList();
            unique(schema);
        }
        protected Object[] pull()throws IOException {
            return child.next();
        }
    }
    public static final class Limit extends Unary {
        final int n;
        int seen;
        Limit(Store s,Map<String,Object>p,Op c) {
            super(s,p,c);
            n=Json.integer(p.get("n"));
            if(n<0)throw new IllegalArgumentException("negative limit");
        }
        protected Object[] pull()throws IOException {
            if(seen>=n)return null;
            Object[]r=child.next();
            if(r!=null)seen++;
            return r;
        }
    }
    static final class Source extends Op {
        final Temp file;
        Cursor cursor;
        Source(Store s,Temp t,Meter m) {
            super(s,Json.obj("op","temporary"),t.schema,m);
            file=t;
        }
        public void open() {
            opened=true;
            cursor=file.cursor();
        }
        protected Object[] pull()throws IOException {
            return cursor.next();
        }
    }
    static Temp spool(Op owner,Op input)throws IOException {
        Temp t=owner.temp(input.schema);
        input.open();
        try {
            Object[]v;
            while((v=input.next())!=null)t.add(v);
        }
        finally {
            input.close();
        }
        owner.store.pool.flushAll();
        return t;
    }
    static List<Object> allKeys(List<Col>s) {
        return s.stream().map(c->(Object)List.of(c.name(),"asc")).toList();
    }
    public static final class Sort extends Op {
        final Op child;
        final int[] key;
        final boolean[] desc;
        final List<Temp> runs=new ArrayList<>();
        Merger merge;
        Cursor single;
        public int passes,initialRuns;
        Sort(Store s,Map<String,Object>p,Op c) {
            this(s,p,c,new Meter());
        }
        Sort(Store s,Map<String,Object>p,Op c,Meter m) {
            super(s,p,c.schema,m);
            child=c;
            input(c);
            List<Object>k=Json.list(p.get("keys"));
            key=new int[k.size()];
            desc=new boolean[k.size()];
            for(int i=0; i<key.length; i++) {
                List<Object>v=Json.list(k.get(i));
                if(v.size()!=2)throw new IllegalArgumentException("sort key must be [column, direction]");
                key[i]=index(schema,Json.str(v.get(0)));
                String d=Json.str(v.get(1)).toLowerCase(Locale.ROOT);
                if(!d.equals("asc")&&!d.equals("desc"))throw new IllegalArgumentException("bad sort direction "+d);
                desc[i]=d.equals("desc");
            }
        }
        int compare(byte[]a,int startA,byte[]b,int startB) {
            meter.comparisons++;
            for(int i=0; i<key.length; i++) {
                int column=key[i];
                int x=Data.fieldOffset(schema,a,startA,column),y=Data.fieldOffset(schema,b,startB,column);
                int c=Data.compareField(schema.get(column),a,x,b,y);
                if(c!=0)return desc[i]?-c:c;
            }
            return 0;
        }
        void writeRun(List<byte[]>rows)throws IOException {
            rows.sort((a,b)->compare(a,0,b,0));
            Temp t=temp(schema);
            for(byte[]r:rows)t.addEncoded(r);
            runs.add(t);
        }
        public void open()throws IOException {
            super.open();
            Temp raw=spool(this,child);
            Cursor read=raw.cursor();
            long allowance=(long)Math.max(1,store.pool.capacity-2)*PAGE;
            List<byte[]>rows=new ArrayList<>();
            byte[]r;
            while((r=read.nextEncoded())!=null) {
                int bytes=r.length+32;
                if(bytes>allowance)throw new IllegalArgumentException("tuple plus bookkeeping exceeds sort allowance");
                if(charged+bytes>allowance) {
                    writeRun(rows);
                    rows.clear();
                    releaseAll();
                }
                charge(bytes);
                rows.add(r);
            }
            if(!rows.isEmpty())writeRun(rows);
            rows.clear();
            releaseAll();
            read.close();
            raw.close();
            initialRuns=runs.size();
            passes=initialRuns==0?0:1;
            // Merge heads stay inside pinned, packed input pages. Their width
            // cannot multiply decoded Object[] overhead beyond the budget.
            int fan=Math.max(2,store.pool.capacity-2);
            while(runs.size()>fan) {
                List<Temp>next=new ArrayList<>();
                for(int i=0; i<runs.size(); i+=fan) {
                    List<Temp>g=new ArrayList<>(runs.subList(i,Math.min(i+fan,runs.size())));
                    if(g.size()==1) {
                        next.add(g.get(0));
                        continue;
                    }
                    Temp t=temp(schema);
                    try(Merger m=new Merger(g)) {
                        while((r=m.nextEncoded())!=null)t.addEncoded(r);
                    }
                    for(Temp f:g)f.close();
                    next.add(t);
                }
                runs.clear();
                runs.addAll(next);
                passes++;
            }
            if(runs.size()==1)single=runs.get(0).cursor();
            else if(!runs.isEmpty()) {
                merge=new Merger(runs);
                passes++;
            }
            plan.put("actual_passes",passes);
            plan.put("initial_runs",initialRuns);
        }
        protected Object[] pull()throws IOException {
            if(merge==null)return single!=null?single.next():null;
            byte[]r=merge.nextEncoded();
            return r==null?null:decode(schema,r);
        }
        public void close()throws IOException {
            if(merge!=null)merge.close();
            if(single!=null)single.close();
            super.close();
        }
        final class Merger implements AutoCloseable {
            final List<PageCursor> cursors=new ArrayList<>();
            final boolean[]heads;
            int refill=-1;
            boolean closed;
            Merger(List<Temp>files)throws IOException {
                heads=new boolean[files.size()];
                try {
                    for(int i=0; i<files.size(); i++) {
                        PageCursor c=files.get(i).pageCursor();
                        cursors.add(c);
                        heads[i]=c.next();
                    }
                }
                catch(IOException|RuntimeException ex) {
                    close();
                    throw ex;
                }
            }
            byte[] nextEncoded()throws IOException {
                if(refill>=0) {
                    int i=refill;
                    refill=-1;
                    heads[i]=cursors.get(i).next();
                }
                int best=-1;
                for(int i=0; i<heads.length; i++)if(heads[i]) {
                    PageCursor c=cursors.get(i),b=best<0?null:cursors.get(best);
                    if(best<0||compare(c.data(),c.offset(),b.data(),b.offset())<0)best=i;
                }
                if(best<0)return null;
                PageCursor selected=cursors.get(best);
                byte[]r=selected.record();
                // Transfer the returned record to the parent and release this
                // input frame before the parent reserves or writes output.
                selected.releasePage();
                heads[best]=false;
                refill=best;
                return r;
            }
            public void close() {
                if(closed)return;
                closed=true;
                Arrays.fill(heads,false);
                for(PageCursor c:cursors)c.close();
            }
        }
    }
    static Sort sorted(Op owner,Op input,List<Object>keys)throws IOException {
        Sort s=new Sort(owner.store,Json.obj("op","sort","keys",keys),input,new Meter());
        owner.children.add(s);
        s.open();
        return s;
    }
    static Temp sortedFile(Op owner,Temp file,List<Object>keys)throws IOException {
        Sort sort=sorted(owner,new Source(owner.store,file,new Meter()),keys);
        Temp result=owner.temp(file.schema);
        try {
            Object[]r;
            while((r=sort.next())!=null)result.add(r);
        }
        finally {
            sort.close();
        }
        owner.store.pool.flushAll();
        return result;
    }
    public static final class Distinct extends Op {
        final Op child;
        final String mode;
        Op stream;
        Object[]previous;
        List<Temp>parts;
        int partition;
        long prevCharge;
        Iterator<Object[]>hashOutput;
        public void close()throws IOException {
            previous=null;
            hashOutput=null;
            super.close();
        }
        Distinct(Store s,Map<String,Object>p,Op c) {
            super(s,p,c.schema);
            child=c;
            input(c);
            mode=mode(p);
        }
        public void open()throws IOException {
            super.open();
            if(mode.equals("hash")) {
                parts=partition(this,child,null);
            }
            else stream=sorted(this,child,allKeys(schema));
        }
        Object[] hashPull()throws IOException {
            while(true) {
                if(hashOutput!=null&&hashOutput.hasNext())return hashOutput.next();
                if(stream!=null) {
                    Object[]r=sortedNext();
                    if(r!=null)return r;
                    stream.close();
                    stream=null;
                }
                releaseAll();
                hashOutput=null;
                if(partition>=parts.size())return null;
                Temp file=parts.get(partition++);
                Map<List<Object>,Object[]>seen=new LinkedHashMap<>();
                int[]cols=new int[schema.size()];
                for(int i=0; i<cols.length; i++)cols[i]=i;
                boolean overflow=false;
                try(Cursor c=file.cursor()) {
                    Object[]r;
                    while((r=c.next())!=null) {
                        meter.comparisons++;
                        List<Object>k=key(r,cols);
                        if(seen.containsKey(k))continue;
                        long n=Data.charge(schema,r)+80;
                        if(charged+n>(long)(store.pool.capacity-2)*PAGE) {
                            overflow=true;
                            break;
                        }
                        charge(n);
                        seen.put(k,r);
                    }
                }
                if(overflow) {
                    seen.clear();
                    releaseAll();
                    plan.put("overflow_partitions",((Number)plan.getOrDefault("overflow_partitions",0)).intValue()+1);
                    stream=sorted(this,new Source(store,file,new Meter()),allKeys(schema));
                }
                else hashOutput=seen.values().iterator();
            }
        }
        Object[] sortedNext()throws IOException {
            Object[]r;
            while((r=stream.next())!=null) {
                meter.comparisons++;
                if(previous==null||compareRows(previous,r)!=0) {
                    if(prevCharge>0)release(prevCharge);
                    previous=r;
                    prevCharge=Data.charge(schema,r);
                    charge(prevCharge);
                    return r;
                }
            }
            if(prevCharge>0) {
                release(prevCharge);
                prevCharge=0;
            }
            previous=null;
            return null;
        }
        protected Object[] pull()throws IOException {
            if(mode.equals("hash"))return hashPull();
            while(true) {
                if(stream==null) {
                    if(parts==null||partition>=parts.size())return null;
                    Temp t=parts.get(partition++);
                    stream=sorted(this,new Source(store,t,new Meter()),allKeys(schema));
                }
                Object[]r=stream.next();
                if(r==null) {
                    stream.close();
                    stream=null;
                    if(prevCharge>0) {
                        release(prevCharge);
                        prevCharge=0;
                    }
                    previous=null;
                    if(parts==null)return null;
                    continue;
                }
                meter.comparisons++;
                if(previous==null||compareRows(previous,r)!=0) {
                    if(prevCharge>0)release(prevCharge);
                    previous=r;
                    prevCharge=Data.charge(schema,r);
                    charge(prevCharge);
                    return r;
                }
            }
        }
    }
    static int compareRows(Object[]a,Object[]b) {
        for(int i=0; i<a.length; i++) {
            int c=cmp(a[i],b[i]);
            if(c!=0)return c;
        }
        return 0;
    }
    static Object keyValue(Object v) {
        return v instanceof Number?new BigDecimal(v.toString()).stripTrailingZeros():v;
    }
    static List<Object> key(Object[]r,int[]p) {
        List<Object>k=new ArrayList<>();
        for(int i:p)k.add(keyValue(r[i]));
        return k;
    }
    static List<Temp> partition(Op owner,Op input,int[]cols)throws IOException {
        if(cols==null) {
            cols=new int[input.schema.size()];
            for(int i=0; i<cols.length; i++)cols[i]=i;
        }
        int n=owner.store.pool.capacity-1;
        List<Temp>parts=new ArrayList<>();
        for(int i=0; i<n; i++)parts.add(owner.temp(input.schema));
        input.open();
        try {
            Object[]r;
            while((r=input.next())!=null) {
                int hash=key(r,cols).hashCode();
                parts.get(Math.floorMod(hash,n)).add(r);
            }
        }
        finally {
            input.close();
        }
        owner.store.pool.flushAll();
        return parts;
    }
    public static final class Group extends Op {
        final Op child;
        final String mode;
        final int[]keys;
        final List<Object>aggregates;
        final int[]inputs;
        final String[]functions;
        Op stream;
        List<Temp>parts;
        int part;
        Object[]pending;
        boolean done,produced;
        Iterator<Accumulator>hashOutput;
        public void close()throws IOException {
            pending=null;
            hashOutput=null;
            super.close();
        }
        Group(Store s,Map<String,Object>p,Op c) {
            super(s,p,List.of());
            child=c;
            input(c);
            mode=mode(p);
            keys=positions(c.schema,strings(p.get("keys")));
            aggregates=Json.list(p.get("aggregates"));
            inputs=new int[aggregates.size()];
            functions=new String[inputs.length];
            List<Col>out=new ArrayList<>(pickSchema(c.schema,keys));
            for(int i=0; i<inputs.length; i++) {
                List<Object>a=Json.list(aggregates.get(i));
                if(a.size()<2||a.size()>3)throw new IllegalArgumentException("aggregate [function,column,optional alias]");
                String f=Json.str(a.get(0)).toLowerCase(Locale.ROOT),n=Json.str(a.get(1));
                if(!Set.of("count","sum","avg","min","max").contains(f))throw new IllegalArgumentException("unknown aggregate "+f);
                if(n.equals("*")&&!f.equals("count"))throw new IllegalArgumentException("only COUNT accepts *");
                int ix=n.equals("*")?-1:index(c.schema,n);
                inputs[i]=ix;
                functions[i]=f;
                Col col=ix<0?new Col("*","INT",0):c.schema.get(ix);
                if((f.equals("sum")||f.equals("avg"))&&!col.type().equals("INT"))throw new IllegalArgumentException(f+" requires INT");
                String name=a.size()==3?Json.str(a.get(2)):aggregateName(f,n);
                out.add(new Col(name,f.equals("count")?"INT":f.equals("sum")?"BIGINT":f.equals("avg")?"REAL":col.type(),col.length()));
            }
            schema=out;
            unique(schema);
        }
        public void open()throws IOException {
            super.open();
            if(mode.equals("hash")&&keys.length>0) {
                parts=partition(this,child,keys);
            }
            else stream=sorted(this,child,sortKeys());
        }
        List<Object> sortKeys() {
            List<Object>k=new ArrayList<>();
            for(int i:keys)k.add(List.of(child.schema.get(i).name(),"asc"));
            return k;
        }
        final class Accumulator {
            final Object[]group;
            final Object[]state=new Object[functions.length];
            long count;
            Accumulator(Object[]r) {
                group=pick(r,keys);
            }
            void add(Object[]r) {
                count++;
                for(int i=0; i<state.length; i++) {
                    Object v=inputs[i]<0?null:r[inputs[i]];
                    switch(functions[i]) {
                        case "count":break;
                        case "sum","avg":state[i]=Math.addExact(state[i]==null?0L:(Long)state[i],((Number)v).longValue());
                        break;
                        case "min":meter.comparisons++;
                        if(state[i]==null||cmp(v,state[i])<0)state[i]=v;
                        break;
                        case "max":meter.comparisons++;
                        if(state[i]==null||cmp(v,state[i])>0)state[i]=v;
                        break;
                    }
                }
            }
            Object[] result() {
                Object[]out=Arrays.copyOf(group,schema.size());
                for(int i=0; i<state.length; i++)out[keys.length+i]=switch(functions[i]) {
                    case "count"->Math.toIntExact(count);
                    case "avg"->BigDecimal.valueOf((Long)state[i]).divide(BigDecimal.valueOf(count),4,RoundingMode.HALF_UP);
                    default->state[i];
                }
                ;
                return out;
            }
        }
        Object[] hashPull()throws IOException {
            while(true) {
                if(hashOutput!=null&&hashOutput.hasNext())return hashOutput.next().result();
                if(stream!=null) {
                    Object[]r=stream.next();
                    if(r!=null)return r;
                    stream.close();
                    stream=null;
                }
                hashOutput=null;
                releaseAll();
                if(part>=parts.size())return null;
                Temp file=parts.get(part++);
                Map<List<Object>,Accumulator>groups=new LinkedHashMap<>();
                boolean overflow=false;
                try(Cursor c=file.cursor()) {
                    Object[]r;
                    while((r=c.next())!=null) {
                        List<Object>k=key(r,keys);
                        meter.comparisons++;
                        Accumulator a=groups.get(k);
                        if(a==null) {
                            long n=Data.charge(child.schema,r)+128L+64L*functions.length;
                            if(charged+n>(long)(store.pool.capacity-2)*PAGE) {
                                overflow=true;
                                break;
                            }
                            charge(n);
                            a=new Accumulator(r);
                            groups.put(k,a);
                        }
                        a.add(r);
                    }
                }
                if(overflow) {
                    groups.clear();
                    releaseAll();
                    Map<String,Object>p=Json.obj("op","group_by","mode","sort","keys",plan.get("keys"),"aggregates",aggregates);
                    stream=new Group(store,p,new Source(store,file,new Meter()));
                    children.add(stream);
                    stream.open();
                    plan.put("overflow_partitions",((Number)plan.getOrDefault("overflow_partitions",0)).intValue()+1);
                }
                else hashOutput=groups.values().iterator();
            }
        }
        protected Object[] pull()throws IOException {
            if(mode.equals("hash")&&keys.length>0)return hashPull();
            return sortedPull();
        }
        Object[] sortedPull()throws IOException {
            if(done||(keys.length==0&&produced))return null;
            while(true) {
                if(stream==null) {
                    if(parts==null||part>=parts.size()) {
                        done=true;
                        return null;
                    }
                    stream=sorted(this,new Source(store,parts.get(part++),new Meter()),sortKeys());
                }
                Object[]first=pending!=null?pending:stream.next();
                pending=null;
                if(first==null) {
                    stream.close();
                    stream=null;
                    if(parts!=null)continue;
                    done=true;
                    if(keys.length==0) {
                        Object[]v=new Object[functions.length];
                        for(int i=0; i<v.length; i++) {
                            if(!functions[i].equals("count"))throw new IllegalArgumentException("undefined "+functions[i]+" on empty global group");
                            v[i]=0;
                        }
                        return v;
                    }
                    return null;
                }
                long reserve=PAGE;
                charge(reserve);
                try {
                    Object[]out=new Object[schema.size()];
                    for(int i=0; i<keys.length; i++)out[i]=first[keys[i]];
                    Object[]state=new Object[functions.length];
                    long count=0;
                    Object[]r=first;
                    do {
                        count++;
                        for(int i=0; i<state.length; i++) {
                            Object v=inputs[i]<0?null:r[inputs[i]];
                            switch(functions[i]) {
                                case "count":break;
                                case "sum","avg":state[i]=(state[i]==null?0L:(Long)state[i])+((Number)v).longValue();
                                break;
                                case "min":if(state[i]==null||cmp(v,state[i])<0)state[i]=v;
                                meter.comparisons++;
                                break;
                                case "max":if(state[i]==null||cmp(v,state[i])>0)state[i]=v;
                                meter.comparisons++;
                                break;
                            }
                        }
                        r=stream.next();
                        if(r==null)break;
                        meter.comparisons++;
                    }
                    while(key(first,keys).equals(key(r,keys)));
                    pending=r;
                    for(int i=0; i<state.length; i++)out[keys.length+i]=switch(functions[i]) {
                        case "count"->Math.toIntExact(count);
                        case "avg"->BigDecimal.valueOf((Long)state[i]).divide(BigDecimal.valueOf(count),4,RoundingMode.HALF_UP);
                        default->state[i];
                    }
                    ;
                    produced=true;
                    return out;
                }
                finally {
                    release(reserve);
                }
            }
        }
    }
    public static String aggregateName(String f,String n) {
        return f.toLowerCase(Locale.ROOT)+"_"+(n.equals("*")?"star":n.replace('.','_'));
    }
    static abstract class Join extends Op {
        final Op left,right;
        final Syntax.Cond condition;
        int lk=-1,rk=-1;
        Join(Store s,Map<String,Object>p,Op l,Op r,boolean equi) {
            super(s,p,concat(l.schema,r.schema));
            left=l;
            right=r;
            input(l);
            input(r);
            condition=Syntax.condition(Json.text(p,"condition"));
            condition.check(schema);
            if(equi) {
                if(!condition.equijoin(l.schema,r.schema))throw new IllegalArgumentException("requires one equality between left and right columns");
                String ln=Syntax.contains(l.schema,condition.a.name())?condition.a.name():condition.b.name();
                String rn=ln.equals(condition.a.name())?condition.b.name():condition.a.name();
                lk=index(l.schema,ln);
                rk=index(r.schema,rn);
            }
        }
    }
    public static final class BNL extends Join {
        Temp outer,inner;
        Cursor outerRead,innerRead;
        final List<Object[]>block=new ArrayList<>();
        Object[]pending,innerTuple;
        int index;
        long innerBytes;
        boolean streaming,firstInner=true;
        Op activeInner;
        public void close()throws IOException {
            block.clear();
            pending=innerTuple=null;
            if(activeInner!=null)activeInner.close();
            super.close();
        }
        BNL(Store s,Map<String,Object>p,Op l,Op r) {
            super(s,p,l,r,false);
        }
        BNL(Store s,Map<String,Object>p,Op l,Op r,Meter m) {
            this(s,p,l,r);
            shared=m;
        }
        Meter shared;
        public void open()throws IOException {
            super.open();
            streaming=restartable(left)&&restartable(right);
            if(streaming) {
                left.open();
                loadBlock();
            }
            else {
                outer=spool(this,left);
                inner=spool(this,right);
                outerRead=outer.cursor();
                loadBlock();
            }
        }
        boolean restartable(Op o) {
            if(o instanceof Scan)return true;
            if(o instanceof Filter||o instanceof Project||o instanceof Rename||o instanceof Limit)return restartable(o.inputs.get(0));
            if(o instanceof SetOp set&&set.kind.equals("union_all"))return restartable(set.left)&&restartable(set.right);
            return false;
        }
        void shareCounters(Op target,Op original) {
            target.meter=original.meter;
            for(int i=0; i<target.inputs.size(); i++)shareCounters(target.inputs.get(i),original.inputs.get(i));
        }
        void loadStreamBlock()throws IOException {
            if(activeInner!=null)activeInner.close();
            block.clear();
            releaseAll();
            long allowance=(long)(store.pool.capacity-2)*PAGE;
            long worst=48+8L*left.schema.size();
            for(Col c:left.schema)worst+=switch(c.type()) {
                case "INT"->4;
                case "BIGINT","REAL"->8;
                default->2+c.length();
            }
            ;
            while(block.isEmpty()||charged+worst<=allowance) {
                Object[]r=left.next();
                if(r==null)break;
                long n=Data.charge(left.schema,r);
                if(n>allowance)throw new IllegalArgumentException("tuple exceeds BNL block allowance");
                charge(n);
                block.add(r);
            }
            innerTuple=null;
            index=0;
            if(!block.isEmpty()) {
                if(firstInner) {
                    activeInner=right;
                    firstInner=false;
                }
                else {
                    activeInner=build(store,right.plan);
                    shareCounters(activeInner,right);
                }
                activeInner.open();
            }
        }
        void loadBlock()throws IOException {
            if(streaming) {
                loadStreamBlock();
                return;
            }
            block.clear();
            releaseAll();
            long allowance=(long)(store.pool.capacity-2)*PAGE;
            int markPage=outerRead.page,markSlot=outerRead.slot;
            Object[]r=outerRead.next();
            while(r!=null) {
                long n=Data.charge(left.schema,r);
                if(!block.isEmpty()&&charged+n>allowance) {
                    outerRead.page=markPage;
                    outerRead.slot=markSlot;
                    outerRead.end=false;
                    break;
                }
                if(n>allowance)throw new IllegalArgumentException("tuple exceeds BNL block allowance");
                charge(n);
                block.add(r);
                markPage=outerRead.page;
                markSlot=outerRead.slot;
                r=outerRead.next();
            }
            innerRead=inner.cursor();
            innerTuple=null;
            index=0;
        }
        protected Object[] pull()throws IOException {
            while(!block.isEmpty()) {
                if(innerTuple==null) {
                    innerTuple=streaming?activeInner.next():innerRead.next();
                    index=0;
                    if(innerTuple==null) {
                        loadBlock();
                        continue;
                    }
                    innerBytes=Data.charge(right.schema,innerTuple);
                    charge(innerBytes);
                }
                while(index<block.size()) {
                    Object[]r=combine(block.get(index++),innerTuple);
                    meter.comparisons++;
                    if(condition.test(r,schema))return r;
                }
                innerTuple=null;
                release(innerBytes);
                innerBytes=0;
            }
            return null;
        }
    }
    public static final class HashJoin extends Join {
        List<Temp>lp,rp;
        int part;
        Cursor probe;
        Map<Object,List<Object[]>>hash;
        Object[]probeRow;
        List<Object[]>matches;
        int match;
        Op fallback;
        public int overflowPartitions;
        long probeBytes;
        public void close()throws IOException {
            if(hash!=null)hash.clear();
            matches=null;
            probeRow=null;
            super.close();
        }
        HashJoin(Store s,Map<String,Object>p,Op l,Op r) {
            super(s,p,l,r,true);
        }
        public void open()throws IOException {
            super.open();
            lp=partition(this,left,new int[] {
                lk
            }
            );
            rp=partition(this,right,new int[] {
                rk
            }
            );
            plan.put("partition_pages_left",pages(lp));
            plan.put("partition_pages_right",pages(rp));
        }
        List<Integer>pages(List<Temp>p)throws IOException {
            List<Integer>r=new ArrayList<>();
            for(Temp t:p)r.add(t.pages());
            return r;
        }
        boolean nextPartition()throws IOException {
            releaseAll();
            hash=null;
            if(part>=lp.size())return false;
            Temp l=lp.get(part),r=rp.get(part++);
            hash=new HashMap<>();
            long max=(long)(store.pool.capacity-2)*PAGE;
            Cursor c=l.cursor();
            Object[]v;
            boolean overflow=false;
            while((v=c.next())!=null) {
                long n=Data.charge(l.schema,v)+80;
                if(charged+n>max) {
                    overflow=true;
                    break;
                }
                charge(n);
                hash.computeIfAbsent(keyValue(v[lk]),x->new ArrayList<>()).add(v);
            }
            c.close();
            if(overflow) {
                hash=null;
                releaseAll();
                overflowPartitions++;
                plan.put("overflow_partitions",overflowPartitions);
                BNL f=new BNL(store,plan,new Source(store,l,new Meter()),new Source(store,r,new Meter()),meter);
                fallback=f;
                children.add(f);
                f.open();
            }
            else probe=r.cursor();
            return true;
        }
        protected Object[] pull()throws IOException {
            while(true) {
                if(fallback!=null) {
                    Object[]r=fallback.next();
                    if(r!=null)return r;
                    fallback.close();
                    fallback=null;
                    hash=null;
                }
                if(hash==null&&!nextPartition())return null;
                if(fallback!=null)continue;
                if(matches!=null&&match<matches.size()) {
                    meter.comparisons++;
                    return combine(matches.get(match++),probeRow);
                }
                matches=null;
                if(probeBytes>0) {
                    release(probeBytes);
                    probeBytes=0;
                }
                probeRow=probe.next();
                if(probeRow==null) {
                    hash=null;
                    releaseAll();
                    continue;
                }
                probeBytes=Data.charge(right.schema,probeRow);
                charge(probeBytes);
                meter.comparisons++;
                matches=hash.get(keyValue(probeRow[rk]));
                match=0;
            }
        }
    }
    public static final class MergeJoin extends Join {
        Temp lfile,rfile,run;
        Cursor lc,rc,runRead;
        Object[]a,b;
        Object joinKey;
        boolean group;
        public void close()throws IOException {
            a=b=null;
            joinKey=null;
            super.close();
        }
        MergeJoin(Store s,Map<String,Object>p,Op l,Op r) {
            super(s,p,l,r,true);
        }
        public void open()throws IOException {
            super.open();
            Temp l=spool(this,left),r=spool(this,right);
            lfile=sortedFile(this,l,List.of(List.of(left.schema.get(lk).name(),"asc")));
            rfile=sortedFile(this,r,List.of(List.of(right.schema.get(rk).name(),"asc")));
            l.close();
            r.close();
            lc=lfile.cursor();
            rc=rfile.cursor();
            charge(2L*PAGE);
            a=lc.next();
            b=rc.next();
        }
        protected Object[] pull()throws IOException {
            while(a!=null) {
                if(group) {
                    Object[]r=runRead.next();
                    if(r!=null)return combine(a,r);
                    a=lc.next();
                    if(a!=null) {
                        meter.comparisons++;
                        if(cmp(a[lk],joinKey)==0) {
                            runRead.rewind();
                            continue;
                        }
                    }
                    run.close();
                    run=null;
                    group=false;
                    if(a==null)break;
                }
                if(b==null)return null;
                meter.comparisons++;
                int c=cmp(a[lk],b[rk]);
                if(c<0) {
                    a=lc.next();
                    continue;
                }
                if(c>0) {
                    b=rc.next();
                    continue;
                }
                joinKey=a[lk];
                run=temp(right.schema);
                do {
                    run.add(b);
                    b=rc.next();
                    meter.comparisons++;
                }
                while(b!=null&&cmp(b[rk],joinKey)==0);
                runRead=run.cursor();
                group=true;
            }
            return null;
        }
    }
    public static final class SetOp extends Op {
        final Op left,right;
        final String kind;
        boolean onRight;
        Op distinct;
        Cursor lc,rc;
        Object[]a,b;
        boolean all;
        public void close()throws IOException {
            a=b=null;
            super.close();
        }
        SetOp(Store s,Map<String,Object>p,Op l,Op r) {
            super(s,p,l.schema);
            left=l;
            right=r;
            kind=Json.text(p,"op");
            input(l);
            input(r);
            compatible(l.schema,r.schema);
            all=kind.endsWith("_all");
            List<Col>merged=new ArrayList<>();
            for(int i=0; i<l.schema.size(); i++) {
                Col a=l.schema.get(i),b=r.schema.get(i);
                merged.add(new Col(a.name(),a.type(),Math.max(a.length(),b.length())));
            }
            schema=merged;
        }
        public void open()throws IOException {
            super.open();
            if(kind.equals("union_all")) {
                left.open();
                return;
            }
            if(kind.equals("union")) {
                SetOp cat=new SetOp(store,Json.obj("op","union_all"),left,right);
                distinct=new Distinct(store,Json.obj("op","distinct","mode","sort"),cat);
                children.add(distinct);
                distinct.open();
                return;
            }
            Temp l=spool(this,left),r=spool(this,right);
            Temp ls=sortedFile(this,l,allKeys(left.schema)),rs=sortedFile(this,r,allKeys(right.schema));
            l.close();
            r.close();
            charge(2L*PAGE);
            lc=ls.cursor();
            rc=rs.cursor();
            a=lc.next();
            b=rc.next();
        }
        void nextLeft(Object[]old)throws IOException {
            do {
                a=lc.next();
                meter.comparisons++;
            }
            while(!all&&a!=null&&compareRows(old,a)==0);
        }
        protected Object[] pull()throws IOException {
            if(distinct!=null)return distinct.next();
            if(kind.equals("union_all")) {
                if(!onRight) {
                    Object[]r=left.next();
                    if(r!=null)return r;
                    left.close();
                    right.open();
                    onRight=true;
                }
                return right.next();
            }
            while(a!=null) {
                while(b!=null) {
                    meter.comparisons++;
                    if(compareRows(b,a)>=0)break;
                    Object[]old=b;
                    do {
                        b=rc.next();
                    }
                    while(!all&&b!=null&&compareRows(old,b)==0);
                }
                meter.comparisons++;
                boolean equal=b!=null&&compareRows(a,b)==0;
                Object[]out=a;
                if(all&&equal)b=rc.next();
                nextLeft(out);
                if(kind.startsWith("intersect")?equal:!equal)return out;
            }
            return null;
        }
    }
    public static Map<String,Object> totals(Op root) {
        long[]v=new long[3];
        Set<Meter>seen=Collections.newSetFromMap(new IdentityHashMap<>());
        sum(root,v,seen);
        return Json.obj("tuples_out",root.meter.tuples,"comparisons",v[0],"page_reads",v[1],"page_writes",v[2]);
    }
    static void sum(Op op,long[]v,Set<Meter>seen) {
        if(seen.add(op.meter)) {
            v[0]+=op.meter.comparisons;
            v[1]+=op.meter.reads;
            v[2]+=op.meter.writes;
        }
        for(Op c:op.children)sum(c,v,seen);
    }
    static void excludeTree(Op op,Set<Op>set) {
        if(!set.add(op))return;
        for(Op c:op.children)excludeTree(c,set);
    }
    public static Map<String,Object> ownedCounters(Op op) {
        Set<Op>excluded=Collections.newSetFromMap(new IdentityHashMap<>());
        for(Op c:op.inputs)excludeTree(c,excluded);
        Set<Meter>seen=Collections.newSetFromMap(new IdentityHashMap<>());
        long[]v=new long[3];
        ownedSum(op,excluded,seen,v);
        return Json.obj("tuples_out",op.meter.tuples,"comparisons",v[0],"page_reads",v[1],"page_writes",v[2]);
    }
    static void ownedSum(Op op,Set<Op>excluded,Set<Meter>seen,long[]v) {
        if(excluded.contains(op))return;
        if(seen.add(op.meter)) {
            v[0]+=op.meter.comparisons;
            v[1]+=op.meter.reads;
            v[2]+=op.meter.writes;
        }
        for(Op c:op.children)ownedSum(c,excluded,seen,v);
    }
    public static void trace(Op op,int depth,Appendable out)throws IOException {
        Map<String,Object>c=ownedCounters(op);
        out.append("  ".repeat(depth)).append(Json.text(op.plan,"op")).append(" tuples_out=").append(""+op.meter.tuples).append(" comparisons=").append(""+c.get("comparisons")).append(" reads=").append(""+c.get("page_reads")).append(" writes=").append(""+c.get("page_writes")).append('\n');
        for(Op input:op.inputs)trace(input,depth+1,out);
    }
}
