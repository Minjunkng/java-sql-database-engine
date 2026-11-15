package db;
import java.util.*;
import java.math.BigDecimal;
/** Small dependency-free JSON codec. No regexes and no executable input. */
public final class Json {
    private Json() {
    }
    public static Map<String,Object> obj(Object... kv) {
        Map<String,Object> m = new LinkedHashMap<>();
        for (int i=0; i<kv.length; i+=2) m.put((String)kv[i],kv[i+1]);
        return m;
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> map(Object v) {
        if (!(v instanceof Map)) throw new IllegalArgumentException("expected JSON object");
        return (Map<String,Object>)v;
    }
    @SuppressWarnings("unchecked") public static List<Object> list(Object v) {
        if (!(v instanceof List)) throw new IllegalArgumentException("expected JSON array");
        return (List<Object>)v;
    }
    public static String str(Object v) {
        if (!(v instanceof String)) throw new IllegalArgumentException("expected string, got "+v);
        return (String)v;
    }
    public static int integer(Object v) {
        if (!(v instanceof Number)) throw new IllegalArgumentException("expected integer");
        try {
            return new BigDecimal(v.toString()).intValueExact();
        }
        catch (ArithmeticException ex) {
            throw new IllegalArgumentException("expected 32-bit integer");
        }
    }
    public static String text(Map<String,Object> m,String k) {
        if (!m.containsKey(k)) throw new IllegalArgumentException("missing field '"+k+"'");
        return str(m.get(k));
    }
    public static String write(Object x) {
        StringBuilder b = new StringBuilder();
        append(b,x);
        return b.toString();
    }
    private static void append(StringBuilder b,Object x) {
        if (x==null) b.append("null");
        else if (x instanceof String) {
            b.append('"');
            for (char c:((String)x).toCharArray()) {
                switch(c) {
                    case '"': b.append("\\\"");
                    break;
                    case '\\': b.append("\\\\");
                    break;
                    case '\n': b.append("\\n");
                    break;
                    case '\r': b.append("\\r");
                    break;
                    case '\t': b.append("\\t");
                    break;
                    case '\b': b.append("\\b");
                    break;
                    case '\f': b.append("\\f");
                    break;
                    default: if (c<32) b.append(String.format("\\u%04x",(int)c));
                    else b.append(c);
                }
            }
            b.append('"');
        }
        else if (x instanceof Map) {
            b.append('{');
            boolean first=true;
            for (Map.Entry<?,?> e:((Map<?,?>)x).entrySet()) {
                if (!first) b.append(',');
                first=false;
                append(b,e.getKey().toString());
                b.append(':');
                append(b,e.getValue());
            }
            b.append('}');
        }
        else if (x instanceof Iterable) {
            b.append('[');
            boolean first=true;
            for (Object y:(Iterable<?>)x) {
                if (!first) b.append(',');
                first=false;
                append(b,y);
            }
            b.append(']');
        }
        else if (x instanceof Object[]) append(b,Arrays.asList((Object[])x));
        else if (x instanceof Number || x instanceof Boolean) b.append(x);
        else throw new IllegalArgumentException("not JSON: "+x.getClass());
    }
    public static Object parse(String s) {
        Reader r=new Reader(s);
        Object v=r.value();
        r.ws();
        if (r.p!=s.length()) throw r.err("trailing input");
        return v;
    }
    private static final class Reader {
        final String s;
        int p;
        Reader(String s) {
            this.s=s;
        }
        IllegalArgumentException err(String m) {
            return new IllegalArgumentException("JSON byte "+p+": "+m);
        }
        void ws() {
            while(p<s.length() && Character.isWhitespace(s.charAt(p))) p++;
        }
        boolean take(char c) {
            ws();
            if(p<s.length()&&s.charAt(p)==c) {
                p++;
                return true;
            }
            return false;
        }
        void need(char c) {
            if(!take(c))throw err("expected "+c);
        }
        String string() {
            need('"');
            StringBuilder b=new StringBuilder();
            while(p<s.length()) {
                char c=s.charAt(p++);
                if(c=='"') return b.toString();
                if(c<32) throw err("control character in string");
                if(c=='\\') {
                    if(p==s.length())throw err("unfinished escape");
                    c=s.charAt(p++);
                    switch(c) {
                        case '"':case '\\':case '/': b.append(c);
                        break;
                        case 'n':b.append('\n');
                        break;
                        case 'r':b.append('\r');
                        break;
                        case 't':b.append('\t');
                        break;
                        case 'b':b.append('\b');
                        break;
                        case 'f':b.append('\f');
                        break;
                        case 'u': if(p+4>s.length())throw err("unfinished unicode");
                        try {
                            b.append((char)Integer.parseInt(s.substring(p,p+4),16));
                        }
                        catch(NumberFormatException e) {
                            throw err("bad unicode");
                        }
                        p+=4;
                        break;
                        default: throw err("unknown escape");
                    }
                }
                else b.append(c);
            }
            throw err("unterminated string");
        }
        Object value() {
            ws();
            if(p==s.length())throw err("expected value");
            char c=s.charAt(p);
            if(c=='"')return string();
            if(take('{')) {
                Map<String,Object> m=new LinkedHashMap<>();
                if(take('}'))return m;
                do {
                    String k=string();
                    need(':');
                    if(m.containsKey(k))throw err("duplicate key "+k);
                    m.put(k,value());
                }
                while(take(','));
                need('}');
                return m;
            }
            if(take('[')) {
                List<Object>a=new ArrayList<>();
                if(take(']'))return a;
                do {
                    a.add(value());
                }
                while(take(','));
                need(']');
                return a;
            }
            for(String k:new String[] {
                "true","false","null"
            }
            )if(s.startsWith(k,p)) {
                p+=k.length();
                return k.equals("null")?null:k.equals("true");
            }
            int start=p;
            if(s.charAt(p)=='-')p++;
            if(p==s.length()||!Character.isDigit(s.charAt(p)))throw err("bad number");
            if(s.charAt(p)=='0')p++;
            else while(p<s.length()&&Character.isDigit(s.charAt(p)))p++;
            if(p<s.length()&&s.charAt(p)=='.') {
                p++;
                int a=p;
                while(p<s.length()&&Character.isDigit(s.charAt(p)))p++;
                if(a==p)throw err("bad fraction");
            }
            if(p<s.length()&&(s.charAt(p)=='e'||s.charAt(p)=='E')) {
                p++;
                if(p<s.length()&&(s.charAt(p)=='+'||s.charAt(p)=='-'))p++;
                int a=p;
                while(p<s.length()&&Character.isDigit(s.charAt(p)))p++;
                if(a==p)throw err("bad exponent");
            }
            try {
                return new BigDecimal(s.substring(start,p));
            }
            catch(NumberFormatException e) {
                throw err("bad number");
            }
        }
    }
}
