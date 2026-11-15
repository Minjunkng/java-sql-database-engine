package db;
import java.util.*;
import java.util.function.Function;
import static db.Data.*;
/** Pure hand-written tokenizer and reusable boolean-condition parser. */
public final class Syntax {
    private Syntax() {
    }
    public static final class Error extends IllegalArgumentException {
        public final String category;
        public final int line,column;
        public Error(String c,String m,Token t) {
            super("error: "+c+": "+m+" at line "+t.line+", column "+t.column);
            category=c;
            line=t.line;
            column=t.column;
        }
    }
    public record Token(String kind,String text,int line,int column) {
        boolean is(String s) {
            return kind.equals(s)||(kind.equals("word")&&text.equalsIgnoreCase(s));
        }
    }
    static boolean start(char c) {
        return c=='_'||(c>='a'&&c<='z')||(c>='A'&&c<='Z');
    }
    static boolean digit(char c) {
        return c>='0'&&c<='9';
    }
    public static List<Token> lex(String s) {
        List<Token>t=new ArrayList<>();
        int i=0,l=1,c=1;
        while(i<s.length()) {
            char x=s.charAt(i);
            if(Character.isWhitespace(x)) {
                if(x=='\n') {
                    l++;
                    c=1;
                }
                else c++;
                i++;
                continue;
            }
            if(x=='-'&&i+1<s.length()&&s.charAt(i+1)=='-') {
                while(i<s.length()&&s.charAt(i)!='\n') {
                    i++;
                    c++;
                }
                continue;
            }
            int p=i,cl=c,ln=l;
            if(start(x)) {
                i++;
                while(i<s.length()&&(start(s.charAt(i))||digit(s.charAt(i))))i++;
                c+=i-p;
                t.add(new Token("word",s.substring(p,i),ln,cl));
                continue;
            }
            if(digit(x)||((x=='-'||x=='+')&&i+1<s.length()&&digit(s.charAt(i+1)))) {
                i++;
                while(i<s.length()&&digit(s.charAt(i)))i++;
                c+=i-p;
                t.add(new Token("int",s.substring(p,i),ln,cl));
                continue;
            }
            if(x=='\'') {
                i++;
                c++;
                StringBuilder b=new StringBuilder();
                boolean closed=false;
                while(i<s.length()) {
                    char z=s.charAt(i++);
                    c++;
                    if(z=='\'') {
                        if(i<s.length()&&s.charAt(i)=='\'') {
                            i++;
                            c++;
                            b.append(z);
                        }
                        else {
                            closed=true;
                            break;
                        }
                    }
                    else {
                        if(z=='\n') {
                            l++;
                            c=1;
                        }
                        b.append(z);
                    }
                }
                if(!closed)throw new Error("lexical","unterminated string",new Token("", "",ln,cl));
                t.add(new Token("string",b.toString(),ln,cl));
                continue;
            }
            String op=String.valueOf(x);
            if((x=='<'||x=='>'||x=='!')&&i+1<s.length()&&(s.charAt(i+1)=='='||(x=='<'&&s.charAt(i+1)=='>')))op+=s.charAt(++i);
            if(!Set.of("(",")",",",".",";","*","=","<",">","<=",">=","<>","!=").contains(op))throw new Error("lexical","unexpected character '"+x+"'",new Token("","",ln,cl));
            i++;
            c+=op.length();
            t.add(new Token(op,op,ln,cl));
        }
        t.add(new Token("end","",l,c));
        return t;
    }
    public static class Parser {
        public final List<Token> tokens;
        public int at;
        public Parser(String s) {
            tokens=lex(s);
        }
        public Token now() {
            return tokens.get(at);
        }
        public boolean is(String k) {
            return now().is(k);
        }
        public boolean take(String k) {
            if(is(k)) {
                at++;
                return true;
            }
            return false;
        }
        public Token need(String k) {
            Token t=now();
            if(!take(k))throw new Error("syntax","expected "+k+", found '"+t.text+"'",t);
            return t;
        }
        public String name() {
            return need("word").text;
        }
        public String column() {
            String n=name();
            if(take("."))n+="."+name();
            return n;
        }
        public int integer() {
            Token t=need("int");
            try {
                return Integer.parseInt(t.text);
            }
            catch(NumberFormatException ex) {
                throw new Error("type","INT outside signed 32-bit range",t);
            }
        }
        public Arg arg() {
            Token t=now();
            if(take("string"))return new Arg(null,t.text,null,null,t);
            if(is("int"))return new Arg(null,integer(),null,null,t);
            String n=column();
            if(take("(")) {
                String a=take("*")?"*":column();
                need(")");
                if(!Set.of("COUNT","SUM","AVG","MIN","MAX").contains(n.toUpperCase(Locale.ROOT)))throw new Error("aggregate","unknown aggregate "+n,t);
                return new Arg(null,null,n.toLowerCase(Locale.ROOT),a,t);
            }
            return new Arg(n,null,null,null,t);
        }
        public Cond condition() {
            return or();
        }
        Cond or() {
            Cond c=and();
            while(take("OR"))c=new Cond("or",c,and(),null,null,now());
            return c;
        }
        Cond and() {
            Cond c=not();
            while(take("AND"))c=new Cond("and",c,not(),null,null,now());
            return c;
        }
        Cond not() {
            Token t=now();
            if(take("NOT"))return new Cond("not",not(),null,null,null,t);
            if(take("(")) {
                Cond c=condition();
                need(")");
                return c;
            }
            Arg a=arg();
            Token op=now();
            if(!Set.of("=","!=","<>","<",">","<=",">=").contains(op.kind))throw new Error("syntax","expected comparison operator",op);
            at++;
            return new Cond(op.kind,null,null,a,arg(),t);
        }
    }
    public record Arg(String name,Object literal,String function,String input,Token token) {
        public String text() {
            return name!=null?name:function!=null?function.toUpperCase(Locale.ROOT)+"("+input+")":literal instanceof String?"'"+((String)literal).replace("'","''")+"'":literal.toString();
        }
        public Arg rename(Function<String,String>f) {
            return name!=null?new Arg(f.apply(name),null,null,null,token):function!=null?new Arg(null,null,function,input.equals("*")?"*":f.apply(input),token):this;
        }
        public Set<String> refs() {
            return name!=null?Set.of(name):function!=null&&!input.equals("*")?Set.of(input):Set.of();
        }
    }
    public static final class Cond {
        public final String op;
        public final Cond left,right;
        public final Arg a,b;
        public final Token token;
        public Cond(String o,Cond l,Cond r,Arg a,Arg b,Token t) {
            op=o;
            left=l;
            right=r;
            this.a=a;
            this.b=b;
            token=t;
        }
        public String text() {
            if(op.equals("not"))return "NOT ("+left.text()+")";
            if(left!=null)return "("+left.text()+") "+op.toUpperCase(Locale.ROOT)+" ("+right.text()+")";
            return a.text()+" "+op+" "+b.text();
        }
        public Cond map(Function<Arg,Arg>f) {
            return left!=null?new Cond(op,left.map(f),right==null?null:right.map(f),null,null,token):new Cond(op,null,null,f.apply(a),f.apply(b),token);
        }
        public Cond rename(Function<String,String>f) {
            return map(a->a.rename(f));
        }
        public Set<String> refs() {
            Set<String>s=new LinkedHashSet<>();
            if(left!=null) {
                s.addAll(left.refs());
                if(right!=null)s.addAll(right.refs());
            }
            else {
                s.addAll(a.refs());
                s.addAll(b.refs());
            }
            return s;
        }
        public List<Cond> conjunctions() {
            if(!op.equals("and"))return List.of(this);
            List<Cond>l=new ArrayList<>(left.conjunctions());
            l.addAll(right.conjunctions());
            return l;
        }
        public void check(List<Col>s) {
            if(left!=null) {
                left.check(s);
                if(right!=null)right.check(s);
                return;
            }
            String x=type(a,s),y=type(b,s);
            if(!x.equals(y)&&!(Set.of("INT","BIGINT","REAL").contains(x)&&Set.of("INT","BIGINT","REAL").contains(y)))throw new Error("type","cannot compare "+x+" with "+y,token);
        }
        static String type(Arg a,List<Col>s) {
            if(a.function!=null)throw new Error("aggregate","aggregate not permitted here",a.token);
            return a.name!=null?s.get(index(s,a.name)).type():a.literal instanceof Number?"INT":"VARCHAR";
        }
        Object value(Arg a,Object[]row,List<Col>s) {
            return a.name!=null?row[index(s,a.name)]:a.literal;
        }
        public boolean test(Object[]row,List<Col>s) {
            if(op.equals("and"))return left.test(row,s)&&right.test(row,s);
            if(op.equals("or"))return left.test(row,s)||right.test(row,s);
            if(op.equals("not"))return !left.test(row,s);
            int v=cmp(value(a,row,s),value(b,row,s));
            return switch(op) {
                case "="->v==0;
                case "!=","<>"->v!=0;
                case "<"->v<0;
                case ">"->v>0;
                case "<="->v<=0;
                default->v>=0;
            }
            ;
        }
        public boolean equijoin(List<Col>l,List<Col>r) {
            if(!op.equals("=")||a.name==null||b.name==null)return false;
            return (contains(l,a.name)&&contains(r,b.name))||(contains(l,b.name)&&contains(r,a.name));
        }
    }
    public static boolean contains(List<Col>s,String n) {
        return s.stream().anyMatch(c->c.name().equals(n));
    }
    public static Cond condition(String s) {
        Parser p=new Parser(s);
        Cond c=p.condition();
        p.need("end");
        return c;
    }
    public static Cond and(Cond a,Cond b) {
        if(a==null)return b;
        if(b==null)return a;
        return new Cond("and",a,b,null,null,a.token);
    }
}
