package db;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static db.Data.*;
/** The sole owner of database, input, output, and temporary-file I/O. */
public final class Storage {
    private Storage() {
    }
    public static String readText(String p)throws IOException {
        return Files.readString(Path.of(p),StandardCharsets.UTF_8);
    }
    public static BufferedReader reader(String p)throws IOException {
        return Files.newBufferedReader(Path.of(p),StandardCharsets.UTF_8);
    }
    public static void writeText(String p,String text)throws IOException {
        Files.writeString(Path.of(p),text,StandardCharsets.UTF_8);
    }
    public static final class Meter {
        public long tuples,comparisons,reads,writes;
        public Map<String,Object> json() {
            return Json.obj("tuples_out",tuples,"comparisons",comparisons,"page_reads",reads,"page_writes",writes);
        }
    }
    public static final class Disk implements AutoCloseable {
        public final Path path;
        final RandomAccessFile file;
        public long reads,writes;
        public Disk(Path path)throws IOException {
            this.path=path.toAbsolutePath().normalize();
            file=new RandomAccessFile(path.toFile(),"rw");
            if(file.length()%PAGE!=0)throw new IOException("file is not page aligned: "+path);
        }
        public int numPages()throws IOException {
            return Math.toIntExact(file.length()/PAGE);
        }
        public byte[] readPage(int id)throws IOException {
            if(id<0||id>=numPages())throw new IOException("page "+id+" outside "+path.getFileName());
            byte[]p=new byte[PAGE];
            file.seek((long)id*PAGE);
            file.readFully(p);
            reads++;
            return p;
        }
        public void writePage(int id,byte[]p)throws IOException {
            if(id<0||p.length!=PAGE)throw new IOException("invalid page write");
            file.seek((long)id*PAGE);
            file.write(p);
            writes++;
        }
        // Allocation extends the file but is not a counted read/write call.
        public int allocatePage()throws IOException {
            int id=numPages();
            file.setLength((long)(id+1)*PAGE);
            return id;
        }
        public void close()throws IOException {
            file.close();
        }
    }
    private record Key(Disk disk,int page) {
    }
    public static final class Frame {
        Key key;
        public byte[] data;
        int pins;
        boolean dirty,ref;
        long access;
        Meter owner;
        Frame(Key k,byte[]d) {
            key=k;
            data=d;
        }
    }
    public static final class Pool {
        public final int capacity;
        public final String policy;
        final Frame[] frames;
        final Map<Key,Integer> table=new HashMap<>();
        int hand;
        long tick;
        public long hits,misses,evictions,reads,writes;
        int reserved,peakFrames,peakPins;
        long workingBytes,peakWorkingBytes;
        public Pool(int b,String p) {
            if(b<1)throw new IllegalArgumentException("frames must be positive");
            if(!p.equals("lru")&&!p.equals("clock"))throw new IllegalArgumentException("policy must be lru or clock");
            capacity=b;
            policy=p;
            frames=new Frame[b];
        }
        private int resident() {
            return table.size();
        }
        private int pinned() {
            int n=0;
            for(Frame f:frames)if(f!=null&&f.pins>0)n++;
            return n;
        }
        private void peak() {
            peakFrames=Math.max(peakFrames,resident()+reserved);
            peakPins=Math.max(peakPins,pinned());
            peakWorkingBytes=Math.max(peakWorkingBytes,workingBytes);
            if(resident()+reserved>capacity)throw new IllegalStateException("frame budget exceeded");
        }
        private void write(Frame f)throws IOException {
            if(f.dirty) {
                f.key.disk.writePage(f.key.page,f.data);
                writes++;
                if(f.owner!=null)f.owner.writes++;
                f.dirty=false;
            }
        }
        private int victim() {
            if(policy.equals("lru")) {
                int v=-1;
                long t=Long.MAX_VALUE;
                for(int i=0; i<capacity; i++)if(frames[i]!=null&&frames[i].pins==0&&frames[i].access<t) {
                    v=i;
                    t=frames[i].access;
                }
                return v;
            }
            for(int n=0; n<=2*capacity; n++) {
                int i=hand;
                hand=(hand+1)%capacity;
                Frame f=frames[i];
                if(f==null)continue;
                if(f.pins>0)continue;
                if(f.ref) {
                    f.ref=false;
                    continue;
                }
                return i;
            }
            return -1;
        }
        private void remove(int i,boolean eviction)throws IOException {
            Frame f=frames[i];
            if(f==null)return;
            if(f.pins!=0)throw new IllegalStateException("cannot evict pinned page");
            write(f);
            table.remove(f.key);
            frames[i]=null;
            if(eviction)evictions++;
        }
        public void reserveBytes(long bytes)throws IOException {
            if(bytes<0)throw new IllegalArgumentException("negative memory request");
            int n=(int)((workingBytes+bytes+PAGE-1)/PAGE);
            if(n>capacity-1)throw new IllegalStateException("working memory needs too many frames");
            while(resident()+n>capacity) {
                int v=victim();
                if(v<0)throw new IllegalStateException("no unpinned frame available");
                remove(v,true);
            }
            workingBytes+=bytes;
            reserved=n;
            peak();
        }
        public void releaseBytes(long bytes) {
            workingBytes-=bytes;
            if(workingBytes<0)throw new IllegalStateException("unbalanced memory release");
            reserved=(int)((workingBytes+PAGE-1)/PAGE);
        }
        private Frame install(Disk d,int id,boolean fresh,Meter owner)throws IOException {
            if(!fresh&&(id<0||id>=d.numPages()))throw new IllegalArgumentException("page "+id+" outside "+d.path.getFileName());
            Key k=new Key(d,id);
            Integer at=table.get(k);
            if(at!=null) {
                Frame f=frames[at];
                f.pins++;
                f.access=++tick;
                f.ref=true;
                hits++;
                peak();
                return f;
            }
            int slot=-1;
            if(resident()<capacity-reserved) {
                for(int n=0; n<capacity; n++) {
                    int i=policy.equals("clock")?(hand+n)%capacity:n;
                    if(frames[i]==null) {
                        slot=i;
                        break;
                    }
                }
            }
            if(slot<0) {
                slot=victim();
                if(slot<0)throw new IllegalStateException("no unpinned frame available");
                remove(slot,true);
            }
            byte[]p=fresh?new byte[PAGE]:d.readPage(id);
            if(!fresh) {
                misses++;
                reads++;
                if(owner!=null)owner.reads++;
            }
            Frame f=new Frame(k,p);
            f.pins=1;
            f.ref=true;
            f.access=++tick;
            f.dirty=fresh;
            f.owner=owner;
            frames[slot]=f;
            table.put(k,slot);
            if(policy.equals("clock"))hand=(slot+1)%capacity;
            peak();
            return f;
        }
        public Frame fetch(Disk d,int id,Meter m)throws IOException {
            return install(d,id,false,m);
        }
        public Frame newPage(Disk d,Meter m)throws IOException {
            // Refuse before allocating when all frames are pinned.
            if(resident()>=capacity-reserved&&pinned()==resident())throw new IllegalStateException("no unpinned frame available");
            int id=d.allocatePage();
            return install(d,id,true,m);
        }
        public void unpin(Frame f,boolean dirty,Meter owner) {
            if(f.pins<=0||!table.containsKey(f.key))throw new IllegalStateException("unpin of nonresident or unpinned page");
            f.pins--;
            if(dirty) {
                f.dirty=true;
                f.owner=owner;
            }
        }
        public void flushAll()throws IOException {
            for(Frame f:frames)if(f!=null)write(f);
        }
        public void discard(Disk d,boolean flush)throws IOException {
            for(int i=0; i<capacity; i++)if(frames[i]!=null&&frames[i].key.disk==d) {
                if(!flush)frames[i].dirty=false;
                remove(i,false);
            }
        }
        public void cold()throws IOException {
            if(pinned()!=0)throw new IllegalStateException("pinned page at phase boundary");
            for(int i=0; i<capacity; i++)remove(i,false);
        }
        public Map<String,Object> stats() {
            return Json.obj("hits",hits,"misses",misses,"evictions",evictions,"reads",reads,"writes",writes);
        }
        public Map<String,Object> memory() {
            return Json.obj("frames_budget",capacity,"peak_frames",peakFrames,"peak_pinned",peakPins,"peak_working_bytes",peakWorkingBytes,"working_bytes_at_close",workingBytes,"pinned_at_close",pinned());
        }
        public void assertReleased() {
            if(pinned()!=0||workingBytes!=0)throw new IllegalStateException("unreleased operator memory or pins");
        }
    }
    public static final class Table {
        public String name;
        public List<Col> schema;
        public int pages;
        public long tuples;
        public Map<String,Object> statistics;
        Table(String n,List<Col>s) {
            name=n;
            schema=s;
        }
        Map<String,Object> json() {
            return Json.obj("name",name,"schema",schemaJson(schema),"file",name+".db","first_page",0,"num_pages",pages,"num_tuples",tuples,"statistics",statistics);
        }
    }
    public static final class Store implements AutoCloseable {
        public final Path dir;
        public final Pool pool;
        final Map<String,Disk> disks=new LinkedHashMap<>();
        public final Map<String,Table> catalog=new LinkedHashMap<>();
        final Set<Temp> temps=new LinkedHashSet<>();
        int tempId;
        boolean changed;
        public Store(String directory,int frames,String policy)throws IOException {
            dir=Path.of(directory);
            Files.createDirectories(dir);
            pool=new Pool(frames,policy);
            readCatalog();
        }
        public Disk disk(String name)throws IOException {
            Disk d=disks.get(name);
            if(d==null) {
                d=new Disk(dir.resolve(name));
                disks.put(name,d);
            }
            return d;
        }
        public Table table(String n) {
            Table t=catalog.get(n);
            if(t==null)throw new IllegalArgumentException("unknown table '"+n+"'");
            return t;
        }
        public static void identifier(String n) {
            if(n.isEmpty()||!(Character.isLetter(n.charAt(0))||n.charAt(0)=='_'))throw new IllegalArgumentException("bad identifier "+n);
            for(char c:n.toCharArray())if(!(Character.isLetterOrDigit(c)||c=='_'))throw new IllegalArgumentException("bad identifier "+n);
        }
        public static void tableIdentifier(String n) {
            identifier(n);
            if(n.equals("catalog"))throw new IllegalArgumentException("reserved table name 'catalog': catalog.db stores database metadata");
        }
        public void checkCreateName(String n)throws IOException {
            tableIdentifier(n);
            if(catalog.containsKey(n))throw new IllegalArgumentException("table exists: "+n);
            Path target=dir.resolve(n+".db");
            if(!Files.exists(target))return;
            if(Files.isSameFile(target,dir.resolve("catalog.db")))throw new IllegalArgumentException("table file '"+n+".db' aliases catalog.db");
            for(Table t:catalog.values()) {
                Path existing=dir.resolve(t.name+".db");
                if(Files.exists(existing)&&Files.isSameFile(target,existing))throw new IllegalArgumentException("table file '"+n+".db' aliases table '"+t.name+"'");
            }
            if(Files.size(target)!=0)throw new IllegalArgumentException("table file already exists: "+n+".db");
        }
        public void create(String n,List<Col>s)throws IOException {
            checkCreateName(n);
            if(s.isEmpty())throw new IllegalArgumentException("empty schema");
            unique(s);
            for(Col c:s) {
                identifier(c.name());
                if(!Set.of("INT","VARCHAR").contains(c.type()))throw new IllegalArgumentException("base tables require INT or VARCHAR");
            }
            Table t=new Table(n,List.copyOf(s));
            Disk d=disk(n+".db");
            Frame f=pool.newPage(d,null);
            initDir(f.data,0);
            pool.unpin(f,true,null);
            catalog.put(n,t);
            changed=true;
            saveCatalog();
        }
        void readCatalog()throws IOException {
            Disk d=disk("catalog.db");
            if(d.numPages()==0)return;
            ByteArrayOutputStream b=new ByteArrayOutputStream();
            for(int i=0; i<d.numPages(); i++) {
                Frame f=pool.fetch(d,i,null);
                int n=u16(f.data,4);
                if(n>4088)throw new IOException("corrupt catalog page");
                b.write(f.data,8,n);
                pool.unpin(f,false,null);
            }
            for(Object o:Json.list(Json.parse(b.toString(StandardCharsets.UTF_8)))) {
                Map<String,Object>m=Json.map(o);
                Table t=new Table(Json.text(m,"name"),schema(m.get("schema")));
                t.pages=Json.integer(m.get("num_pages"));
                t.tuples=((Number)m.get("num_tuples")).longValue();
                if(m.get("statistics")!=null)t.statistics=Json.map(m.get("statistics"));
                catalog.put(t.name,t);
            }
        }
        public void saveCatalog()throws IOException {
            if(!changed)return;
            byte[]b=Json.write(catalog.values().stream().map(Table::json).toList()).getBytes(StandardCharsets.UTF_8);
            Disk d=disk("catalog.db");
            pool.discard(d,true);
            d.file.setLength(0);
            for(int off=0; off<b.length; off+=4088) {
                Frame f=pool.newPage(d,null);
                put32(f.data,0,off/4088);
                int n=Math.min(4088,b.length-off);
                put16(f.data,4,n);
                System.arraycopy(b,off,f.data,8,n);
                pool.unpin(f,true,null);
            }
            pool.flushAll();
            changed=false;
        }
        public Heap heap(String n)throws IOException {
            return new Heap(this,table(n),disk(n+".db"));
        }
        public Temp temp(List<Col>s,Meter owner)throws IOException {
            Path p=Files.createTempFile(dir,"tmp-"+(tempId++)+"-",".db");
            Temp t=new Temp(this,new Disk(p),s,owner);
            temps.add(t);
            return t;
        }
        public long load(String name,String file)throws IOException {
            Heap h=heap(name);
            long line=0;
            try(BufferedReader r=reader(file)) {
                String s;
                while((s=r.readLine())!=null) {
                    line++;
                    try {
                        List<String>f=csv(s);
                        if(f.size()!=h.table.schema.size())throw new IllegalArgumentException("wrong number of columns");
                        Object[]v=new Object[f.size()];
                        for(int i=0; i<v.length; i++) {
                            Col c=h.table.schema.get(i);
                            try {
                                v[i]=c.type().equals("INT")?Integer.valueOf(f.get(i)):f.get(i);
                            }
                            catch(NumberFormatException e) {
                                throw new IllegalArgumentException("column "+c.name()+" expects INT");
                            }
                        }
                        h.insert(v);
                    }
                    catch(IllegalArgumentException ex) {
                        throw new IllegalArgumentException("table "+name+" row/line "+line+": "+ex.getMessage());
                    }
                }
            }
            finally {
                saveCatalog();
            }
            return line;
        }
        public void close()throws IOException {
            for(Temp t:new ArrayList<>(temps))t.close();
            saveCatalog();
            pool.flushAll();
            pool.assertReleased();
            for(Disk d:disks.values())d.close();
        }
    }
    static void initDir(byte[]p,int id) {
        put32(p,0,id);
        put32(p,4,-1);
        put16(p,8,0);
    }
    public record RID(int page,int slot) {
    }
    public static final class Heap {
        final Store store;
        public final Table table;
        final Disk disk;
        Heap(Store s,Table t,Disk d) {
            store=s;
            table=t;
            disk=d;
        }
        public RID insert(Object[]row)throws IOException {
            byte[]r=encode(table.schema,row);
            Pool p=store.pool;
            int di=0;
            while(true) {
                Frame df=p.fetch(disk,di,null);
                int count=u16(df.data,8);
                for(int i=0; i<count; i++)if(u16(df.data,14+i*6)>=r.length+4) {
                    int id=i32(df.data,10+i*6);
                    p.unpin(df,false,null);
                    Frame f=p.fetch(disk,id,null);
                    int slot=Data.insert(f.data,r);
                    int free=free(f.data);
                    p.unpin(f,true,null);
                    df=p.fetch(disk,di,null);
                    put16(df.data,14+i*6,free);
                    p.unpin(df,true,null);
                    table.tuples++;
                    table.statistics=null;
                    store.changed=true;
                    return new RID(id,slot);
                }
                int next=i32(df.data,4);
                p.unpin(df,false,null);
                if(next!=-1) {
                    di=next;
                    continue;
                }
                if(count==681) {
                    Frame nd=p.newPage(disk,null);
                    int ndid=nd.key.page;
                    initDir(nd.data,ndid);
                    p.unpin(nd,true,null);
                    df=p.fetch(disk,di,null);
                    put32(df.data,4,ndid);
                    p.unpin(df,true,null);
                    di=ndid;
                    count=0;
                }
                Frame f=p.newPage(disk,null);
                int id=f.key.page;
                f.data=page(id);
                int slot=Data.insert(f.data,r);
                int free=free(f.data);
                p.unpin(f,true,null);
                df=p.fetch(disk,di,null);
                put32(df.data,10+count*6,id);
                put16(df.data,14+count*6,free);
                put16(df.data,8,count+1);
                p.unpin(df,true,null);
                table.pages++;
                table.tuples++;
                table.statistics=null;
                store.changed=true;
                return new RID(id,slot);
            }
        }
        public Object[] get(RID rid)throws IOException {
            if(rid.page<=0)throw new IllegalArgumentException("unknown rid ("+rid.page+","+rid.slot+")");
            Frame f=store.pool.fetch(disk,rid.page,null);
            try {
                validateDataPage(f,rid);
                return decode(table.schema,Data.get(f.data,rid.slot));
            }
            finally {
                store.pool.unpin(f,false,null);
            }
        }
        public void delete(RID rid)throws IOException {
            if(rid.page<=0)throw new IllegalArgumentException("unknown rid ("+rid.page+","+rid.slot+")");
            Frame f=store.pool.fetch(disk,rid.page,null);
            try {
                validateDataPage(f,rid);
                Data.delete(f.data,rid.slot);
            }
            finally {
                store.pool.unpin(f,true,null);
            }
            table.tuples--;
            table.statistics=null;
            store.changed=true;
        }
        void validateDataPage(Frame f,RID rid) {
            int slots=u16(f.data,4),end=u16(f.data,6);
            if(i32(f.data,0)!=rid.page||end>PAGE||end<8+4*slots)throw new IllegalArgumentException("rid ("+rid.page+","+rid.slot+") is not on a data page");
        }
        public HeapScan scan(Meter owner) {
            return new HeapScan(this,owner);
        }
    }
    public static final class HeapScan implements AutoCloseable {
        final Heap heap;
        final Meter owner;
        int dir,entry,slot,pageId=-1;
        boolean end;
        public RID rid;
        HeapScan(Heap h,Meter m) {
            heap=h;
            owner=m;
        }
        public Object[] next()throws IOException {
            if(end)return null;
            Pool p=heap.store.pool;
            while(true) {
                if(pageId>=0) {
                    Frame f=p.fetch(heap.disk,pageId,owner);
                    try {
                        while(slot<u16(f.data,4)) {
                            int s=slot++;
                            if(u16(f.data,8+4*s)==0)continue;
                            rid=new RID(pageId,s);
                            return decode(heap.table.schema,Data.get(f.data,s));
                        }
                    }
                    finally {
                        p.unpin(f,false,owner);
                    }
                    pageId=-1;
                    slot=0;
                }
                Frame d=p.fetch(heap.disk,dir,owner);
                if(entry<u16(d.data,8)) {
                    pageId=i32(d.data,10+6*entry++);
                    p.unpin(d,false,owner);
                }
                else {
                    int next=i32(d.data,4);
                    p.unpin(d,false,owner);
                    if(next==-1) {
                        end=true;
                        return null;
                    }
                    dir=next;
                    entry=0;
                }
            }
        }
        public void close() {
            end=true;
        }
    }
    /** Compact typed, slotted temporary pages, without heap directory overhead. */
    public static final class Temp implements AutoCloseable {
        final Store store;
        public final Disk disk;
        public final List<Col> schema;
        final Meter owner;
        public long rows;
        boolean closed;
        Temp(Store s,Disk d,List<Col>c,Meter m) {
            store=s;
            disk=d;
            schema=List.copyOf(c);
            owner=m;
        }
        public int pages()throws IOException {
            return disk.numPages();
        }
        public void add(Object[]v)throws IOException {
            addEncoded(encode(schema,v));
        }
        public void addEncoded(byte[]r)throws IOException {
            if(r.length>4084)throw new IllegalArgumentException("temporary record too long: "+r.length);
            Pool p=store.pool;
            Frame f;
            int n=pages();
            if(n==0) {
                f=p.newPage(disk,owner);
                f.data=page(0);
            }
            else f=p.fetch(disk,n-1,owner);
            if(free(f.data)<r.length+4) {
                p.unpin(f,false,owner);
                f=p.newPage(disk,owner);
                f.data=page(f.key.page);
            }
            Data.insert(f.data,r);
            p.unpin(f,true,owner);
            rows++;
        }
        public Cursor cursor() {
            return new Cursor(this);
        }
        public PageCursor pageCursor() {
            return new PageCursor(this);
        }
        public void close()throws IOException {
            if(closed)return;
            closed=true;
            store.pool.discard(disk,false);
            disk.close();
            Files.deleteIfExists(disk.path);
            store.temps.remove(this);
        }
    }
    public static final class Cursor implements AutoCloseable {
        final Temp temp;
        int page,slot;
        boolean end;
        Cursor(Temp t) {
            temp=t;
        }
        public Object[] next()throws IOException {
            byte[]r=nextEncoded();
            return r==null?null:decode(temp.schema,r);
        }
        public byte[] nextEncoded()throws IOException {
            if(end)return null;
            Pool p=temp.store.pool;
            while(page<temp.pages()) {
                Frame f=p.fetch(temp.disk,page,temp.owner);
                try {
                    if(slot<u16(f.data,4))return Data.get(f.data,slot++);
                }
                finally {
                    p.unpin(f,false,temp.owner);
                }
                page++;
                slot=0;
            }
            end=true;
            return null;
        }
        public void rewind() {
            page=slot=0;
            end=false;
        }
        public void close() {
            end=true;
        }
    }
    /** A merge input retains its current packed page in a counted pool frame. */
    public static final class PageCursor implements AutoCloseable {
        final Temp temp;
        Frame frame;
        int page,slot=-1;
        boolean end;
        PageCursor(Temp t) {
            temp=t;
        }
        public boolean next()throws IOException {
            if(end)return false;
            slot++;
            while(page<temp.pages()) {
                if(frame==null)frame=temp.store.pool.fetch(temp.disk,page,temp.owner);
                if(slot<u16(frame.data,4))return true;
                releasePage();
                page++;
                slot=0;
            }
            end=true;
            return false;
        }
        public byte[] data() {
            return frame.data;
        }
        public int offset() {
            return u16(frame.data,8+4*slot);
        }
        public byte[] record() {
            return Data.get(frame.data,slot);
        }
        public void releasePage() {
            if(frame!=null) {
                temp.store.pool.unpin(frame,false,temp.owner);
                frame=null;
            }
        }
        public void close() {
            releasePage();
            end=true;
        }
    }
    public static List<String> csv(String s) {
        List<String>out=new ArrayList<>();
        int i=0;
        while(true) {
            StringBuilder b=new StringBuilder();
            if(i<s.length()&&s.charAt(i)=='"') {
                i++;
                boolean done=false;
                while(i<s.length()) {
                    char c=s.charAt(i++);
                    if(c=='"') {
                        if(i<s.length()&&s.charAt(i)=='"') {
                            b.append('"');
                            i++;
                        }
                        else {
                            done=true;
                            break;
                        }
                    }
                    else b.append(c);
                }
                if(!done)throw new IllegalArgumentException("unclosed CSV quote");
                if(i<s.length()&&s.charAt(i)!=',')throw new IllegalArgumentException("text after CSV quote");
            }
            else {
                while(i<s.length()&&s.charAt(i)!=',') {
                    char c=s.charAt(i++);
                    if(c=='"')throw new IllegalArgumentException("CSV quote inside unquoted field");
                    b.append(c);
                }
            }
            out.add(b.toString());
            if(i>=s.length())break;
            i++;
        }
        return out;
    }
    public static Map<String,Object> trace(String file,int b,String policy,String directory)throws IOException {
        try(Store s=new Store(directory,b,policy)) {
            // Trace pages are a separate scratch disk; catalog initialization is excluded.
            Temp tracePages=s.temp(List.of(),null);
            Disk d=tracePages.disk;
            long max=-1;
            try(BufferedReader r=reader(file)) {
                String l;
                while((l=r.readLine())!=null) {
                    if(l.isBlank())continue;
                    long x=Long.parseLong(l.trim());
                    if(x<0||x>Integer.MAX_VALUE)throw new IllegalArgumentException("invalid trace page "+l);
                    max=Math.max(max,x);
                }
            }
            if(max>=0)d.file.setLength((max+1)*PAGE);
            s.pool.cold();
            Pool p=s.pool;
            p.hits=p.misses=p.evictions=p.reads=p.writes=0;
            try(BufferedReader r=reader(file)) {
                String l;
                while((l=r.readLine())!=null) {
                    if(l.isBlank())continue;
                    Frame f=p.fetch(d,Integer.parseInt(l.trim()),null);
                    p.unpin(f,false,null);
                }
            }
            Map<String,Object>m=Json.obj("policy",policy,"frames",b);
            m.putAll(p.stats());
            return m;
        }
    }
}
