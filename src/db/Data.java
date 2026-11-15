package db;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
public final class Data {
    private Data() {
    }
    public static final int PAGE=4096;
    public record Col(String name,String type,int length) {
        public Col {
            if(!Set.of("INT","VARCHAR","REAL","BIGINT").contains(type))throw new IllegalArgumentException("unknown type "+type);
            if(type.equals("VARCHAR")&&(length<1||length>255))throw new IllegalArgumentException("VARCHAR length must be 1..255");
        }
        public List<Object> json() {
            return type.equals("VARCHAR")?List.of(name,type,length):List.of(name,type);
        }
        public Col named(String n) {
            return new Col(n,type,length);
        }
        public String shortName() {
            return name.substring(name.lastIndexOf('.')+1);
        }
    }
    public static List<Object> schemaJson(List<Col>s) {
        return s.stream().map(c->(Object)c.json()).toList();
    }
    public static List<Col> schema(Object j) {
        List<Col>s=new ArrayList<>();
        for(Object x:Json.list(j)) {
            List<Object>a=Json.list(x);
            s.add(new Col(Json.str(a.get(0)),Json.str(a.get(1)),a.size()>2?Json.integer(a.get(2)):0));
        }
        return s;
    }
    public static ByteBuffer buf(byte[]p) {
        return ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
    }
    public static int u16(byte[]p,int i) {
        return Short.toUnsignedInt(buf(p).getShort(i));
    }
    public static int i32(byte[]p,int i) {
        return buf(p).getInt(i);
    }
    public static void put16(byte[]p,int i,int n) {
        buf(p).putShort(i,(short)n);
    }
    public static void put32(byte[]p,int i,int n) {
        buf(p).putInt(i,n);
    }
    public static byte[] page(int id) {
        byte[]p=new byte[PAGE];
        put32(p,0,id);
        put16(p,6,PAGE);
        return p;
    }
    public static int free(byte[]p) {
        return u16(p,6)-8-4*u16(p,4);
    }
    public static int insert(byte[]p,byte[]r) {
        int n=u16(p,4);
        if(free(p)<r.length+4)return -1;
        int o=u16(p,6)-r.length;
        System.arraycopy(r,0,p,o,r.length);
        put16(p,8+4*n,o);
        put16(p,10+4*n,r.length);
        put16(p,4,n+1);
        put16(p,6,o);
        return n;
    }
    public static byte[] get(byte[]p,int slot) {
        if(slot<0||slot>=u16(p,4))throw new IllegalArgumentException("unknown rid ("+i32(p,0)+","+slot+")");
        int o=u16(p,8+4*slot);
        if(o==0)throw new IllegalArgumentException("deleted rid ("+i32(p,0)+","+slot+")");
        return Arrays.copyOfRange(p,o,o+u16(p,10+4*slot));
    }
    public static void delete(byte[]p,int slot) {
        get(p,slot);
        put32(p,8+4*slot,0);
    }
    public static byte[] encode(List<Col>s,Object[]r) {
        if(s.size()!=r.length)throw new IllegalArgumentException("schema expects "+s.size()+" values, got "+r.length);
        int size=0;
        for(int i=0; i<r.length; i++) {
            if(r[i]==null)throw new IllegalArgumentException("NULL is not supported");
            Col c=s.get(i);
            size+=switch(c.type) {
                case "INT"->4;
                case "BIGINT","REAL"->8;
                default->2+r[i].toString().getBytes(StandardCharsets.UTF_8).length;
            }
            ;
        }
        if(size>4084)throw new IllegalArgumentException("record too long: "+size+" bytes (a slot also needs 4 bytes)");
        ByteBuffer b=ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0; i<r.length; i++) {
            Col c=s.get(i);
            switch(c.type) {
                case "INT": if(!(r[i] instanceof Number))throw new IllegalArgumentException("column "+c.name+" expects INT");
                b.putInt(Json.integer(r[i]));
                break;
                case "BIGINT":b.putLong(((Number)r[i]).longValue());
                break;
                case "REAL":b.putDouble(((Number)r[i]).doubleValue());
                break;
                default:if(!(r[i] instanceof String))throw new IllegalArgumentException("column "+c.name+" expects VARCHAR");
                byte[]v=((String)r[i]).getBytes(StandardCharsets.UTF_8);
                if(v.length>c.length)throw new IllegalArgumentException("column "+c.name+" exceeds VARCHAR("+c.length+") in UTF-8 bytes");
                b.putShort((short)v.length);
                b.put(v);
            }
        }
        return b.array();
    }
    public static Object[] decode(List<Col>s,byte[]r) {
        ByteBuffer b=buf(r);
        Object[]v=new Object[s.size()];
        for(int i=0; i<v.length; i++)switch(s.get(i).type) {
            case "INT":v[i]=b.getInt();
            break;
            case "BIGINT":v[i]=b.getLong();
            break;
            case "REAL":v[i]=b.getDouble();
            break;
            default:int n=Short.toUnsignedInt(b.getShort());
            byte[]z=new byte[n];
            b.get(z);
            v[i]=new String(z,StandardCharsets.UTF_8);
        }
        return v;
    }
    public static int index(List<Col>s,String name) {
        int found=-1;
        for(int i=0; i<s.size(); i++)if(s.get(i).name.equals(name)||(!name.contains(".")&&s.get(i).shortName().equals(name))) {
            if(found>=0)throw new IllegalArgumentException("ambiguous column "+name);
            found=i;
        }
        if(found<0)throw new IllegalArgumentException("unknown column "+name);
        return found;
    }
    public static void unique(List<Col>s) {
        Set<String>n=new HashSet<>();
        for(Col c:s)if(!n.add(c.name))throw new IllegalArgumentException("duplicate qualified column "+c.name);
    }
    public static boolean sameType(Col a,Col b) {
        return a.type.equals(b.type);
    }
    public static void compatible(List<Col>a,List<Col>b) {
        if(a.size()!=b.size())throw new IllegalArgumentException("set schema column counts differ");
        for(int i=0; i<a.size(); i++)if(!sameType(a.get(i),b.get(i)))throw new IllegalArgumentException("set schema type mismatch at column "+(i+1));
    }
    public static int cmp(Object a,Object b) {
        if(a instanceof Number&&b instanceof Number)return new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()));
        if(a instanceof String&&b instanceof String)return Arrays.compareUnsigned(((String)a).getBytes(StandardCharsets.UTF_8),((String)b).getBytes(StandardCharsets.UTF_8));
        throw new IllegalArgumentException("comparison type mismatch");
    }
    /** Locate a field in a packed record, including records inside a page. */
    public static int fieldOffset(List<Col>s,byte[]record,int start,int column) {
        int offset=start;
        for(int i=0;i<column;i++)offset+=switch(s.get(i).type) {
            case "INT"->4;
            case "BIGINT","REAL"->8;
            default->2+u16(record,offset);
        };
        return offset;
    }
    public static int compareField(Col c,byte[]a,int x,byte[]b,int y) {
        return switch(c.type) {
            case "INT"->Integer.compare(i32(a,x),i32(b,y));
            case "BIGINT"->Long.compare(buf(a).getLong(x),buf(b).getLong(y));
            case "REAL"->cmp(buf(a).getDouble(x),buf(b).getDouble(y));
            default->Arrays.compareUnsigned(a,x+2,x+2+u16(a,x),b,y+2,y+2+u16(b,y));
        };
    }
    public static Object[] combine(Object[]a,Object[]b) {
        Object[]c=Arrays.copyOf(a,a.length+b.length);
        System.arraycopy(b,0,c,a.length,b.length);
        return c;
    }
    public static int charge(List<Col>s,Object[]r) {
        return encode(s,r).length+48+8*r.length;
    }
    public static double width(List<Col>s) {
        double n=0;
        for(Col c:s)n+=switch(c.type) {
            case "INT"->4;
            case "BIGINT","REAL"->8;
            default->2+c.length/2.0;
        }
        ;
        return n;
    }
}
