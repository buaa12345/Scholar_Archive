package asap;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.*;
import javax.xml.stream.*;
import static asap.Json.*;

/** Converts an authorized file to bounded batches. The original file is kept separately. */
final class ImportFiles {
    static final int BATCH_SIZE=1000;
    static final int MAX_BATCH_BYTES=8*1024*1024;
    static final int MAX_BYTES=100*1024*1024;
    private static final int MAX_CELL=32_768;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Set<String> DBLP_TYPES=Set.of("article","inproceedings","proceedings","book","incollection","phdthesis","mastersthesis","www");
    record Staged(int count,int batches,String format){}

    static Staged stage(Wire.Part file,String key,D source,ObjectsStore objects){
        byte[] raw=file.body();
        if(raw.length>MAX_BYTES)throw ApiError.of(41301,"The import file exceeds 100 MiB.");
        String name=file.fileName();
        String ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        var batch=new ArrayList<D>();
        int[] counts={0,0,2};
        Consumer<D> emit=row->{
            byte[] encoded=Json.bytes(row);
            if(encoded.length+2>MAX_BATCH_BYTES)throw invalid("A single import record exceeds the 8 MiB batch size limit.");
            int projected=counts[2]+encoded.length+(batch.isEmpty()?0:1);
            if(!batch.isEmpty()&&(batch.size()>=BATCH_SIZE||projected>MAX_BATCH_BYTES)){
                objects.put(batchKey(key,counts[1]++),Json.bytes(batch),"application/json");
                batch.clear();
                counts[2]=2;
            }
            batch.add(row);
            counts[0]++;
            counts[2]+=encoded.length+(batch.size()>1?1:0);
        };
        try{
            switch(ext){
                case "json"->json(raw,emit);
                case "csv"->csv(raw,emit,source);
                case "xlsx"->xlsx(raw,emit,source);
                case "xml"->xml(raw,emit);
                default->throw ApiError.of(41501,"Choose a JSON, CSV, XLSX or XML metadata file.");
            }
        }catch(IOException|XMLStreamException e){throw invalid("The file could not be read as "+ext.toUpperCase(Locale.ROOT)+".");}
        if(counts[0]==0)throw invalid("The import file has no records.");
        if(!batch.isEmpty())objects.put(batchKey(key,counts[1]++),Json.bytes(batch),"application/json");
        objects.put(key+"/original",raw,"application/octet-stream");
        return new Staged(counts[0],counts[1],ext);
    }
    static String batchKey(String key,long batch){return key+"/batches/"+batch;}
    private static ApiError invalid(String message){return ApiError.field("file",message);}

    private static void json(byte[] raw,Consumer<D> emit)throws IOException{
        try(JsonParser p=JSON.createParser(raw)){
            JsonToken token=p.nextToken();
            if(token==JsonToken.START_OBJECT){
                while(p.nextToken()==JsonToken.FIELD_NAME){
                    String field=p.currentName();p.nextToken();
                    if(field.equals("records")){
                        jsonArray(p,emit);
                        while(p.nextToken()==JsonToken.FIELD_NAME){p.nextToken();p.skipChildren();}
                        if(p.currentToken()!=JsonToken.END_OBJECT||p.nextToken()!=null)throw invalid("Invalid JSON document.");
                        return;
                    }
                    p.skipChildren();
                }
                throw invalid("Provide a JSON array or a JSON object with a records array.");
            }
            jsonArray(p,emit);
            if(p.nextToken()!=null)throw invalid("Invalid JSON document.");
        }
    }
    private static void jsonArray(JsonParser p,Consumer<D> emit)throws IOException{
        if(p.currentToken()!=JsonToken.START_ARRAY)throw invalid("Provide a JSON array of records.");
        for(JsonToken t=p.nextToken();t!=JsonToken.END_ARRAY;t=p.nextToken()){
            if(t!=JsonToken.START_OBJECT)throw invalid("Each JSON record must be an object.");
            emit.accept(obj(JSON.readValue(p,Map.class)));
        }
    }
    private static final class Table {
        private final Consumer<D> emit;
        private final D source;
        private List<String> header;
        Table(Consumer<D> emit,D source){this.emit=emit;this.source=source;}
        void row(List<String> cells){
            if(cells.stream().allMatch(String::isBlank))return;
            if(header==null){
                header=cells.stream().map(s->s.replace("\ufeff","").strip()).toList();
                if(!header.contains("title")||!header.contains("sourceIdentifier")||
                    !header.contains("type")&&source.ids("supportedTypes").size()!=1||
                    header.stream().filter(s->!s.isBlank()).distinct().count()!=header.stream().filter(s->!s.isBlank()).count())
                    throw invalid("The header requires sourceIdentifier, title and type for a mixed source, without duplicate columns.");
                return;
            }
            if(cells.size()>header.size()&&cells.subList(header.size(),cells.size()).stream().anyMatch(s->!s.isBlank()))
                throw invalid("A row contains columns outside the header.");
            D row=d();
            for(int i=0;i<Math.min(header.size(),cells.size());i++){
                String field=header.get(i),value=cells.get(i).strip();
                if(field.isEmpty()||value.isEmpty())continue;
                String[] path=field.split("\\.",2);
                Object v=value;
                if(Set.of("authors","institutions","fields","keywords").contains(path[path.length-1])){
                    if(value.startsWith("[")){
                        v=Json.parse(value.getBytes(StandardCharsets.UTF_8));
                        if(!(v instanceof List<?>))throw invalid("Array columns must contain a JSON array or use | between values.");
                    }else v=Arrays.asList(value.split("\\s*\\|\\s*"));
                }
                if(path.length==2){
                    D child=row.o(path[0]);child.put(path[1],v);row.put(path[0],child);
                }else row.put(field,v);
            }
            if(!row.containsKey("type")&&source.ids("supportedTypes").size()==1)row.put("type",source.ids("supportedTypes").get(0));
            emit.accept(row);
        }
    }
    private static void csv(byte[] raw,Consumer<D> emit,D source)throws IOException{
        Table table=new Table(emit,source);
        var charset=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
        try(var reader=new PushbackReader(new BufferedReader(new InputStreamReader(new ByteArrayInputStream(raw),charset)))){
            var row=new ArrayList<String>();var cell=new StringBuilder();boolean quoted=false,closed=false;int c;
            while((c=reader.read())!=-1){
                if(quoted){
                    if(c=='"'){
                        int next=reader.read();
                        if(next=='"')cell.append('"');
                        else{quoted=false;closed=true;if(next!=-1)reader.unread(next);}
                    }else cell.append((char)c);
                }else if(c==','||c=='\n'||c=='\r'){
                    row.add(cell.toString());cell.setLength(0);closed=false;
                    if(c!=','){
                        if(c=='\r'){int next=reader.read();if(next!=-1&&next!='\n')reader.unread(next);}
                        table.row(row);row.clear();
                    }
                }else if(c=='"'&&cell.isEmpty()&&!closed)quoted=true;
                else if(closed||c=='"')throw invalid("Invalid quoted CSV cell.");
                else if(c!='\ufeff'||!row.isEmpty()||!cell.isEmpty())cell.append((char)c);
                if(row.size()>256||cell.length()>MAX_CELL)throw invalid("CSV row or cell exceeds the template limit.");
            }
            if(quoted)throw invalid("A quoted CSV cell was not closed.");
            if(!row.isEmpty()||!cell.isEmpty()||closed){row.add(cell.toString());table.row(row);}
        }
    }

    private static XMLStreamReader reader(InputStream in)throws XMLStreamException{
        var factory=XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD,false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
        factory.setXMLResolver((publicId,systemId,base,ns)->{throw new XMLStreamException("External references are disabled");});
        return factory.createXMLStreamReader(in);
    }
    // The XML template is self-contained. DBLP extracts may keep a DOCTYPE header but must
    // use Unicode characters in their record text, since no external DTD/entities are loaded.
    private static void xml(byte[] raw,Consumer<D> emit)throws XMLStreamException{
        var xml=reader(new ByteArrayInputStream(raw));
        try{
            while(xml.hasNext()&&xml.next()!=XMLStreamConstants.START_ELEMENT){}
            String root=xml.getLocalName();
            if(!Set.of("records","dblp").contains(root))throw invalid("Use a records XML template or a self-contained DBLP extract.");
            while(xml.hasNext()){
                int token=xml.next();
                if(token==XMLStreamConstants.END_ELEMENT)break;
                if(token!=XMLStreamConstants.START_ELEMENT)continue;
                String element=xml.getLocalName(),key=xml.getAttributeValue(null,"key"),stamp=xml.getAttributeValue(null,"mdate");
                D row=obj(element(xml,0));
                if(root.equals("records")&&element.equals("record"))emit.accept(row);
                else if(root.equals("dblp")&&DBLP_TYPES.contains(element)&&!element.equals("www")){
                    Object names=row.getOrDefault("author",row.get("editor"));
                    var authors=names instanceof List<?> l?l:names==null?List.of():List.of(names);
                    String url=key!=null&&key.matches("[A-Za-z0-9/_:.+-]+")?"https://dblp.org/rec/"+key:null;
                    emit.accept(d("sourceIdentifier",key,"updatedAt",stamp,"type","PAPER","title",row.s("title"),"year",row.s("year"),
                        "authors",authors,"paper",d("publicationYear",row.s("year"),"journalOrConference",row.s("journal",row.s("booktitle")),
                            "volume",row.get("volume"),"pages",row.get("pages")),"source",d("name","DBLP","recordUrl",url)));
                }
            }
            while(xml.hasNext())xml.next();
        }finally{xml.close();}
    }
    private static Object element(XMLStreamReader xml,int depth)throws XMLStreamException{
        if(depth>16)throw invalid("XML nesting is too deep.");
        String parent=xml.getLocalName();StringBuilder text=new StringBuilder();D children=d();
        while(xml.hasNext()){
            int token=xml.next();
            if(token==XMLStreamConstants.END_ELEMENT)break;
            if(token==XMLStreamConstants.CHARACTERS||token==XMLStreamConstants.CDATA){
                text.append(xml.getText());if(text.length()>MAX_CELL)throw invalid("XML field is too long.");
            }else if(token==XMLStreamConstants.ENTITY_REFERENCE)throw invalid("Use Unicode characters instead of XML entities from an external DTD.");
            else if(token==XMLStreamConstants.START_ELEMENT){
                String name=xml.getLocalName();Object value=element(xml,depth+1);
                if(Set.of("i","b","tt","sub","sup","ref").contains(name)&&value instanceof String s){text.append(s);continue;}
                if(children.containsKey(name)){
                    Object previous=children.get(name);
                    var values=new ArrayList<Object>(previous instanceof List<?> list?list:List.of(previous));
                    values.add(value);
                    if(values.size()>256)throw invalid("XML field has too many values.");
                    children.put(name,values);
                }else children.put(name,value);
                if(children.size()>256)throw invalid("XML record has too many fields.");
            }
        }
        if(Set.of("authors","institutions","fields","keywords").contains(parent)){
            var out=new ArrayList<Object>();
            for(Object value:children.values())if(value instanceof List<?> list)out.addAll(list);else out.add(value);
            return out.isEmpty()?Arrays.asList(text.toString().strip().split("\\s*\\|\\s*")):out;
        }
        return children.isEmpty()?text.toString().strip():children;
    }

    private static void xlsx(byte[] raw,Consumer<D> emit,D source)throws IOException,XMLStreamException{
        var shared=new ArrayList<String>();
        readEntry(raw,"xl/sharedStrings.xml",xml->{
            while(xml.hasNext())if(xml.next()==XMLStreamConstants.START_ELEMENT&&xml.getLocalName().equals("si")){
                shared.add(sheetText(xml,"si"));
                if(shared.size()>1_000_000)throw invalid("The workbook has too many shared cells.");
            }
        });
        Table table=new Table(emit,source);
        boolean found=readEntry(raw,"xl/worksheets/sheet1.xml",xml->{
            List<String> cells=null;
            while(xml.hasNext()){
                int token=xml.next();
                if(token==XMLStreamConstants.START_ELEMENT&&xml.getLocalName().equals("row"))cells=new ArrayList<>();
                else if(token==XMLStreamConstants.START_ELEMENT&&xml.getLocalName().equals("c")&&cells!=null){
                    String ref=xml.getAttributeValue(null,"r"),kind=xml.getAttributeValue(null,"t");
                    int col=0;
                    if(ref!=null)for(int i=0;i<ref.length()&&Character.isUpperCase(ref.charAt(i));i++){
                        col=col*26+ref.charAt(i)-'A'+1;
                        if(col>256)throw invalid("The worksheet has too many template columns.");
                    }
                    int at=col==0?cells.size():col-1;
                    if(at>=256)throw invalid("The worksheet has too many template columns.");
                    String value=sheetText(xml,"c");
                    if("s".equals(kind)){
                        try{value=shared.get(Integer.parseInt(value));}
                        catch(IndexOutOfBoundsException|NumberFormatException ex){throw invalid("Invalid workbook shared string.");}
                    }
                    while(cells.size()<=at)cells.add("");
                    cells.set(at,value);
                }else if(token==XMLStreamConstants.END_ELEMENT&&xml.getLocalName().equals("row")&&cells!=null){
                    table.row(cells);cells=null;
                }
            }
        });
        if(!found)throw invalid("Use the first worksheet of an XLSX template.");
    }
    private static String sheetText(XMLStreamReader xml,String end)throws XMLStreamException{
        StringBuilder value=new StringBuilder();
        while(xml.hasNext()){
            int t=xml.next();String name=xml.hasName()?xml.getLocalName():"";
            if(t==XMLStreamConstants.END_ELEMENT&&name.equals(end))break;
            if(t==XMLStreamConstants.START_ELEMENT&&name.equals("f"))throw invalid("Workbook templates must contain values, without formulas.");
            if(t==XMLStreamConstants.START_ELEMENT&&(name.equals("v")||name.equals("t"))){
                value.append(xml.getElementText());
                if(value.length()>MAX_CELL)throw invalid("Workbook cell is too long.");
            }
        }
        return value.toString();
    }
    private interface XmlAction {void read(XMLStreamReader xml)throws XMLStreamException;}
    private static boolean readEntry(byte[] raw,String name,XmlAction action)throws IOException,XMLStreamException{
        // Limit all decompression including skipped entries and avoid extracting paths.
        try(var zip=new ZipInputStream(new ByteArrayInputStream(raw))){
            ZipEntry entry;long[] remaining={150L*1024*1024};byte[] buffer=new byte[8192];
            while((entry=zip.getNextEntry())!=null){
                InputStream bounded=new FilterInputStream(zip){
                    private void charge(long count)throws IOException{if(count>0&&(remaining[0]-=count)<0)throw new IOException("Workbook expansion limit");}
                    @Override public int read()throws IOException{int value=in.read();if(value!=-1)charge(1);return value;}
                    @Override public int read(byte[] b,int off,int len)throws IOException{int count=in.read(b,off,len);charge(count);return count;}
                    @Override public void close(){}
                };
                if(entry.getName().equals(name)){
                    var xml=reader(bounded);
                    try{action.read(xml);}finally{xml.close();}
                    return true;
                }
                while(bounded.read(buffer)!=-1){}
                zip.closeEntry();
            }
            return false;
        }
    }
    private ImportFiles(){}
}
