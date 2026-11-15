package db;
import java.util.*;
import java.nio.file.*;
import static db.Data.*;
import static db.Storage.*;

/** Contract checks that need direct access to pin/slot APIs. */
public final class StorageChecks {
    static void require(boolean b,String m){if(!b)throw new AssertionError(m);}
    interface Action {void run()throws Exception;}
    static void fails(Action a,String term)throws Exception{try{a.run();}catch(IllegalStateException|IllegalArgumentException e){require(e.getMessage().contains(term),e.getMessage());return;}throw new AssertionError("expected failure: "+term);}
    public static void main(String[]args)throws Exception{
        byte[]p=page(7);require(free(p)==4088,"empty free");
        Data.insert(p,new byte[13]);require(u16(p,6)==4083&&free(p)==4071,"insert13");
        Data.insert(p,new byte[20]);require(u16(p,6)==4063&&free(p)==4047,"insert20");
        Data.insert(p,new byte[13]);require(u16(p,6)==4050&&free(p)==4030,"insert13 again");
        Data.delete(p,1);require(u16(p,4)==3&&free(p)==4030&&i32(p,12)==0,"delete stable rid");
        fails(()->Data.get(p,1),"deleted rid");fails(()->Data.delete(p,1),"deleted rid");
        List<Col>s=List.of(new Col("a","INT",0),new Col("b","VARCHAR",5),new Col("c","INT",0));
        byte[]r=encode(s,new Object[]{42,"bob",7});require(r.length==13&&r[0]==42&&r[4]==3&&r[6]=='b'&&r[9]==7,"little endian bytes");
        require(Arrays.equals(decode(s,r),new Object[]{42,"bob",7}),"record roundtrip");
        Path dir=Path.of(args[0]);Files.createDirectories(dir);
        try(Disk disk=new Disk(dir.resolve("pins.db"))){Pool pool=new Pool(2,"lru");Frame a=pool.newPage(disk,null),b=pool.newPage(disk,null);fails(()->pool.newPage(disk,null),"no unpinned");require(disk.numPages()==2,"failed allocation must not extend disk");pool.unpin(a,true,null);fails(()->pool.unpin(a,false,null),"unpin");Frame c=pool.newPage(disk,null);require(b.pins==1,"pinned page survived");pool.unpin(b,true,null);pool.unpin(c,true,null);pool.flushAll();require(pool.writes==3,"dirty eviction plus flush");pool.assertReleased();long evictions=pool.evictions;fails(()->pool.fetch(disk,99,null),"outside");require(pool.evictions==evictions,"invalid read changed replacement state");}
        try(Store st=new Store(dir.resolve("heap").toString(),2,"clock")){st.create("R",s);Heap h=st.heap("R");RID first=null;for(int i=0;i<500;i++){RID id=h.insert(new Object[]{i,"bob",7});if(first==null)first=id;}require(h.table.pages==3,"240 tuples per data page");require((Integer)h.get(first)[0]==0,"stable rid get");fails(()->h.get(new RID(0,0)),"rid");fails(()->h.delete(new RID(0,0)),"rid");h.delete(first);int n=0;List<RID>ids=new ArrayList<>();try(HeapScan scan=h.scan(null)){while(scan.next()!=null){ids.add(scan.rid);n++;}}require(n==499,"scan delete");for(RID id:ids)h.delete(id);try(HeapScan scan=h.scan(null)){require(scan.next()==null,"all deleted empty scan");}require(st.pool.peakPins<=2,"scan pins");st.saveCatalog();}
        try(Store st=new Store(dir.resolve("heap").toString(),2,"lru")){require(st.table("R").tuples==0&&st.table("R").pages==3,"catalog persisted");}
        try(Store st=new Store(dir.resolve("directories").toString(),2,"lru")){
            List<Col>wide=new ArrayList<>();for(int i=0;i<15;i++)wide.add(new Col("c"+i,"VARCHAR",255));
            st.create("Wide",wide);Heap h=st.heap("Wide");Object[]row=new Object[15];Arrays.fill(row,"x".repeat(255));
            for(int i=0;i<682;i++)h.insert(row);
            require(h.table.pages==682,"data pages exclude both heap directories");
            fails(()->h.get(new RID(682,0)),"data page");
            int count=0;try(HeapScan scan=h.scan(null)){while(scan.next()!=null)count++;}
            require(count==682,"scan crosses 681-entry directory boundary");
        }
        System.out.println("Storage contract checks passed");
    }
}
