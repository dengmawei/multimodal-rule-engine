import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** One-time maintenance tool: only explicit platform tables, no DROP or database creation. */
class RenameBusinessTables {
  public static void main(String[] args) throws Exception {
    var credentials=new Properties();try(var reader=Files.newBufferedReader(Path.of(args[0]))){credentials.load(reader);}
    var names=new LinkedHashMap<String,String>();
    var matcher=java.util.regex.Pattern.compile("\"(wp01_t[0-9]+_[a-z_]+)\"\\s*:\\s*\"([a-z_]+)\"").matcher(Files.readString(Path.of(args[1])));
    while(matcher.find())names.put(matcher.group(1),matcher.group(2));
    if(names.size()!=18)throw new IllegalStateException("Expected explicit 18-table migration");
    try(var c=DriverManager.getConnection(credentials.getProperty("jdbc.url"),credentials.getProperty("jdbc.username"),credentials.getProperty("jdbc.password"))){
      if(!"gewu_it".equals(c.getCatalog()))throw new IllegalStateException("Wrong database");
      var existing=new HashSet<String>();try(var q=c.createStatement();var r=q.executeQuery("SHOW TABLES")){while(r.next())existing.add(r.getString(1));}
      var counts=new LinkedHashMap<String,Long>();var clauses=new ArrayList<String>();
      for(var e:names.entrySet()){
        if(existing.contains(e.getKey())&&existing.contains(e.getValue()))throw new IllegalStateException("Both old and new table exist: "+e.getValue());
        if(existing.contains(e.getKey())){counts.put(e.getValue(),count(c,e.getKey()));clauses.add("`"+e.getKey()+"` TO `"+e.getValue()+"`");}
      }
      if(!clauses.isEmpty())try(var q=c.createStatement()){q.execute("RENAME TABLE "+String.join(",",clauses));}
      for(var e:counts.entrySet()){long actual=count(c,e.getKey());if(actual!=e.getValue())throw new IllegalStateException("Row count changed: "+e.getKey());System.out.println(e.getKey()+": rows preserved="+actual);}
      System.out.println("Renamed tables="+clauses.size()+"; unrelated tables untouched");
    }
  }
  static long count(Connection c,String table)throws SQLException{try(var q=c.createStatement();var r=q.executeQuery("SELECT COUNT(*) FROM `"+table+"`")){r.next();return r.getLong(1);}}
}
