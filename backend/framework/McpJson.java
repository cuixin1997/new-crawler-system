package framework;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Strict, bounded JSON for MCP, typed form definitions, and task parameters requiring exact numbers. */
public final class McpJson {
    private final String input;
    private int position,nodes;
    private McpJson(String input) { this.input=input; }
    public static Object read(byte[] bytes) { return read(utf8(bytes)); }
    public static Object read(String text) {
        if(text==null) throw invalid();
        McpJson parser=new McpJson(text); Object result=parser.value(0); parser.whitespace();
        if(parser.position!=text.length()) throw invalid(); return result;
    }
    static String utf8(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch(CharacterCodingException invalid) { throw invalid(); }
    }
    private Object value(int depth) {
        if(depth>64 || ++nodes>250_000) throw invalid();
        whitespace(); if(position>=input.length()) throw invalid(); char c=input.charAt(position);
        if(c=='{') return object(depth+1); if(c=='[') return array(depth+1); if(c=='"') return string();
        if(c=='t') { literal("true"); return true; } if(c=='f') { literal("false"); return false; } if(c=='n') { literal("null"); return null; }
        if(c=='-' || digit(c)) return number(); throw invalid();
    }
    private Map<String,Object> object(int depth) {
        position++; Map<String,Object> result=new LinkedHashMap<>(); whitespace(); if(take('}')) return result;
        while(true) {
            whitespace(); if(position>=input.length() || input.charAt(position)!='"') throw invalid();
            String key=string(); if(result.containsKey(key)) throw invalid(); whitespace(); if(!take(':')) throw invalid();
            result.put(key,value(depth)); whitespace(); if(take('}')) return result; if(!take(',')) throw invalid();
        }
    }
    private List<Object> array(int depth) {
        position++; List<Object> result=new ArrayList<>(); whitespace(); if(take(']')) return result;
        while(true) { result.add(value(depth)); whitespace(); if(take(']')) return result; if(!take(',')) throw invalid(); }
    }
    private String string() {
        position++; StringBuilder result=new StringBuilder();
        while(position<input.length()) {
            char c=input.charAt(position++); if(c=='"') return result.toString(); if(c<32) throw invalid();
            if(c=='\\') {
                if(position>=input.length()) throw invalid(); c=input.charAt(position++);
                switch(c) {
                    case '"','\\','/' -> result.append(c);
                    case 'b' -> result.append('\b'); case 'f' -> result.append('\f'); case 'n' -> result.append('\n'); case 'r' -> result.append('\r'); case 't' -> result.append('\t');
                    case 'u' -> {
                        char code=unicode(); if(Character.isLowSurrogate(code)) throw invalid(); result.append(code);
                        if(Character.isHighSurrogate(code)) { if(!take('\\')||!take('u')) throw invalid(); char low=unicode(); if(!Character.isLowSurrogate(low)) throw invalid(); result.append(low); }
                    }
                    default -> throw invalid();
                }
            } else if(Character.isHighSurrogate(c)) {
                if(position>=input.length() || !Character.isLowSurrogate(input.charAt(position))) throw invalid(); result.append(c).append(input.charAt(position++));
            } else { if(Character.isLowSurrogate(c)) throw invalid(); result.append(c); }
        }
        throw invalid();
    }
    private char unicode() {
        if(position+4>input.length()) throw invalid(); int value=0;
        for(int i=0;i<4;i++) { char c=input.charAt(position++); int d=Character.digit(c,16); if(d<0||c>127) throw invalid(); value=value*16+d; }
        return (char)value;
    }
    private Number number() {
        int start=position; take('-'); if(!take('0')) digits(); else if(position<input.length()&&digit(input.charAt(position))) throw invalid();
        boolean decimal=false; if(take('.')) { decimal=true; digits(); } if(take('e')||take('E')) { decimal=true; if(!take('+')) take('-'); digits(); }
        if(position-start>256) throw invalid(); String token=input.substring(start,position);
        try {
            if(decimal) { BigDecimal value=new BigDecimal(token); if(Math.abs((long)value.scale())>10_000) throw invalid(); return value; }
            try { return Long.valueOf(token); } catch(NumberFormatException large) { return new BigInteger(token); }
        } catch(NumberFormatException invalid) { throw invalid(); }
    }
    private void digits() { int start=position; while(position<input.length()&&digit(input.charAt(position))) position++; if(position==start) throw invalid(); }
    private static boolean digit(char c) { return c>='0'&&c<='9'; }
    private void literal(String value) { if(!input.startsWith(value,position)) throw invalid(); position+=value.length(); }
    private void whitespace() { while(position<input.length()) { char c=input.charAt(position); if(c!=' '&&c!='\t'&&c!='\n'&&c!='\r') return; position++; } }
    private boolean take(char c) { if(position<input.length()&&input.charAt(position)==c) { position++; return true; } return false; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid JSON"); }
}
