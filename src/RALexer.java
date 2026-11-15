import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/** Pure reusable Bonus 1 library layer. */
public class RALexer extends RATree {
    public static final class Scanner {
        final String source;
        int index = 0;
        int line;
        int column = 1;
        boolean onlySpacesOnLine = true;
        Scanner(String text, int startLine) {
            source = text.replace("\r\n", "\n").replace('\r', '\n');
            line = startLine;
        }
        char peek(int ahead) {
            int p = index + ahead;
            return p < source.length() ? source.charAt(p) : '\0';
        }
        char take() {
            char c = source.charAt(index++);
            if (c == '\n') {
                line++; column = 1; onlySpacesOnLine = true;
            } else {
                column++;
                if (c != ' ' && c != '\t') onlySpacesOnLine = false;
            }
            return c;
        }
        List<Token> scan() {
            List<Token> result = new ArrayList<>();
            while (index < source.length()) {
                char c = peek(0);
                if (c == ' ' || c == '\t' || c == '\n') { take(); continue; }
                if (c == '/' && peek(1) == '/' && onlySpacesOnLine) {
                    while (index < source.length() && peek(0) != '\n') take();
                    continue;
                }
                Pos start = new Pos(line, column);
                if (identStart(c)) {
                    StringBuilder word = new StringBuilder();
                    do { word.append(take()); } while (identPart(peek(0)));
                    result.add(new Token(TK.WORD, word.toString(), start));
                    continue;
                }
                if (digit(c) || (c == '-' && digit(peek(1)))) {
                    StringBuilder num = new StringBuilder();
                    if (c == '-') num.append(take());
                    do { num.append(take()); } while (digit(peek(0)));
                    if (peek(0) == '.' && digit(peek(1))) {
                        num.append(take());
                        do { num.append(take()); } while (digit(peek(0)));
                    }
                    result.add(new Token(TK.NUMBER, num.toString(), start));
                    continue;
                }
                if (c == '\'') {
                    take();
                    StringBuilder decoded = new StringBuilder();
                    boolean closed = false;
                    while (index < source.length() && peek(0) != '\n') {
                        if (peek(0) == '\'') {
                            take();
                            if (peek(0) == '\'') { take(); decoded.append('\''); }
                            else { closed = true; break; }
                        } else decoded.append(take());
                    }
                    if (!closed) throw error("lexical error", "unterminated quoted string", start);
                    result.add(new Token(TK.STRING, decoded.toString(), start));
                    continue;
                }
                take();
                switch (c) {
                    case '(': result.add(new Token(TK.LP, "(", start)); break;
                    case ')': result.add(new Token(TK.RP, ")", start)); break;
                    case '[': result.add(new Token(TK.LB, "[", start)); break;
                    case ']': result.add(new Token(TK.RB, "]", start)); break;
                    case '{': result.add(new Token(TK.LBRACE, "{", start)); break;
                    case '}': result.add(new Token(TK.RBRACE, "}", start)); break;
                    case ',': result.add(new Token(TK.COMMA, ",", start)); break;
                    case '.': result.add(new Token(TK.DOT, ".", start)); break;
                    case '=': result.add(new Token(TK.EQ, "=", start)); break;
                    case '>':
                        if (peek(0) == '=') { take(); result.add(new Token(TK.GE, ">=", start)); }
                        else result.add(new Token(TK.GT, ">", start));
                        break;
                    case '<':
                        if (peek(0) == '=') { take(); result.add(new Token(TK.LE, "<=", start)); }
                        else result.add(new Token(TK.LT, "<", start));
                        break;
                    case '!':
                        if (peek(0) == '=') { take(); result.add(new Token(TK.NE, "!=", start)); }
                        else throw error("lexical error", "expected '=' after '!'", start);
                        break;
                    default:
                        throw error("lexical error", "unexpected character '" + c + "'", start);
                }
            }
            result.add(new Token(TK.END, "", new Pos(line, column)));
            return result;
        }
    }

    public static String trim(String s) { return s.trim(); }
    public static boolean ignoredLine(String line) {
        String s = trim(line);
        return s.isEmpty() || s.startsWith("//");
    }
    public static boolean numericSpelling(String s) {
        int i = s.startsWith("-") ? 1 : 0;
        int first = i;
        while (i < s.length() && digit(s.charAt(i))) i++;
        if (i == first) return false;
        if (i < s.length() && s.charAt(i) == '.') {
            i++; int fraction = i;
            while (i < s.length() && digit(s.charAt(i))) i++;
            if (i == fraction) return false;
        }
        return i == s.length();
    }
}
