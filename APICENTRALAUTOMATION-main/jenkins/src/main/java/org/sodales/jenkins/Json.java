package org.sodales.jenkins;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

/** Small strict JSON reader for the backend's response contract (no runtime dependencies). */
final class Json {
    private final String input;
    private int pos;
    private Json(String input) { this.input = input; }
    static Map<String, Object> object(String input) throws IOException {
        Json p = new Json(input);
        Object value = p.value(0);
        p.space();
        if (p.pos != input.length() || !(value instanceof Map<?,?>)) throw p.bad();
        @SuppressWarnings("unchecked") Map<String,Object> result = (Map<String,Object>) value;
        return result;
    }
    private IOException bad() { return new IOException("Invalid backend JSON at position " + pos); }
    private void space() { while (pos < input.length() && " \t\r\n".indexOf(input.charAt(pos)) >= 0) pos++; }
    private boolean take(char c) { space(); if (pos < input.length() && input.charAt(pos)==c) { pos++; return true; } return false; }
    private void expect(char c) throws IOException { if (!take(c)) throw bad(); }
    private Object value(int depth) throws IOException {
        if (depth > 64) throw bad();
        space(); if (pos == input.length()) throw bad();
        char c = input.charAt(pos);
        if (c == '"') return string();
        if (take('{')) {
            Map<String,Object> result = new LinkedHashMap<>();
            if (take('}')) return result;
            do { String key = string(); expect(':'); if (result.containsKey(key)) throw bad(); result.put(key, value(depth+1)); } while (take(','));
            expect('}'); return result;
        }
        if (take('[')) {
            List<Object> result = new ArrayList<>();
            if (take(']')) return result;
            do { result.add(value(depth+1)); } while (take(','));
            expect(']'); return result;
        }
        for (String literal : List.of("true","false","null")) {
            if (input.startsWith(literal,pos)) { pos += literal.length(); return literal.equals("null") ? null : Boolean.valueOf(literal); }
        }
        int start = pos;
        while (pos < input.length() && "-+0123456789.eE".indexOf(input.charAt(pos)) >= 0) pos++;
        String number = input.substring(start,pos);
        if (!number.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw bad();
        try { return new BigDecimal(number); } catch (NumberFormatException e) { throw bad(); }
    }
    private String string() throws IOException {
        expect('"'); StringBuilder b = new StringBuilder();
        while (pos < input.length()) {
            char c = input.charAt(pos++);
            if (c == '"') return b.toString();
            if (c < 32) throw bad();
            if (c != '\\') { b.append(c); continue; }
            if (pos == input.length()) throw bad();
            c = input.charAt(pos++);
            switch (c) {
                case '"', '\\', '/' -> b.append(c);
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    if (pos+4 > input.length()) throw bad();
                    try { b.append((char)Integer.parseInt(input.substring(pos,pos+4),16)); }
                    catch(NumberFormatException e) { throw bad(); }
                    pos+=4;
                }
                default -> throw bad();
            }
        }
        throw bad();
    }
    static String string(Map<String,Object> map,String key) throws IOException {
        Object value=map.get(key); if (!(value instanceof String s) || s.isBlank()) throw new IOException("Backend response missing "+key); return s;
    }
    static int count(Map<String,Object> map,String key) throws IOException {
        try { int n=((BigDecimal)map.get(key)).intValueExact(); if(n>=0)return n; } catch(RuntimeException ignored) {}
        throw new IOException("Invalid backend count "+key);
    }
}
