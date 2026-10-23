package android.database.sqlite

import android.content.ContentValues
import android.content.Context

class Cursor(private val rows:List<List<Any?>>):AutoCloseable {
    private var index = -1
    fun moveToFirst():Boolean {index=0;return rows.isNotEmpty()}
    fun moveToNext():Boolean {index++;return index<rows.size}
    fun getString(column:Int)=rows[index][column].toString()
    fun getLong(column:Int)=getString(column).toLong()
    fun getInt(column:Int)=getString(column).toInt()
    override fun close(){}
}
class SQLiteDatabase {
    companion object {const val CONFLICT_REPLACE=5;const val CONFLICT_IGNORE=4}
    private var tables=mutableMapOf<String,MutableList<MutableMap<String,Any?>>>()
    private var saved:MutableMap<String,MutableList<MutableMap<String,Any?>>>?=null
    private var committed=false
    fun setForeignKeyConstraintsEnabled(value:Boolean){}
    fun execSQL(sql:String){}
    fun beginTransaction(){check(saved==null);saved=tables.mapValues{(_,rows)->rows.map{it.toMutableMap()}.toMutableList()}.toMutableMap();committed=false}
    fun setTransactionSuccessful(){committed=true}
    fun endTransaction(){if(!committed)tables=saved!!;saved=null}
    fun rawQuery(sql:String,args:Array<out String>?):Cursor {
        val match=Regex("SELECT (.+?) FROM ([a-z_]+)(?: WHERE (.+?))?(?: ORDER BY .+)?$").matchEntire(sql)?:error(sql)
        val select=match.groupValues[1];val table=match.groupValues[2];val where=match.groupValues[3]
        val keys=if(where.isEmpty())emptyList()else where.split(" AND ").map{it.substringBefore("=").trim()}
        val filtered=tables[table].orEmpty().filter{row->keys.withIndex().all{(i,key)->row[key].toString()==args!![i]}}
        val columns=select.removePrefix("DISTINCT ").split(',').map{it.trim()}
        val rows=filtered.map{row->columns.map{row[it]}}
        return Cursor(if(select.startsWith("DISTINCT "))rows.distinct()else rows)
    }
    private fun primary(table:String)=when(table){
        "policies"->listOf("source");"selected"->listOf("app");"bindings"->listOf("binding")
        "counts"->listOf("app","account","day");"cycles"->listOf("app","account");"events"->listOf("id")
        "meters"->listOf("app","process");"uncertain"->listOf("app","account","day");"account_profiles"->listOf("app");else->error(table)}
    fun insertWithOnConflict(table:String,nullHack:String?,values:ContentValues,mode:Int):Long {
        val rows=tables.getOrPut(table){mutableListOf()};val keys=primary(table)
        val found=rows.firstOrNull{row->keys.all{row[it]==values.values[it]}}
        if(found!=null){if(mode==CONFLICT_IGNORE)return -1;rows.remove(found)}
        rows.add(values.values.toMutableMap());return rows.size.toLong()
    }
    fun insertOrThrow(table:String,nullHack:String?,values:ContentValues)=insertWithOnConflict(table,nullHack,values,CONFLICT_REPLACE)
    fun delete(table:String,where:String?,args:Array<String>?):Int {
        val rows=tables[table]?:return 0
        val before=rows.size
        if(where==null)rows.clear()
        else {val key=where.substringBefore('=').trim();rows.removeAll{it[key].toString()==args!![0]}}
        return before-rows.size
    }
}
abstract class SQLiteOpenHelper(context:Context,private val name:String,factory:Any?,version:Int) {
    companion object {private val databases=mutableMapOf<String,SQLiteDatabase>()}
    val writableDatabase:SQLiteDatabase get()=databases.getOrPut(name){SQLiteDatabase().also{onConfigure(it);onCreate(it)}}
    fun setWriteAheadLoggingEnabled(enabled:Boolean){}
    open fun onConfigure(db:SQLiteDatabase){}
    abstract fun onCreate(db:SQLiteDatabase)
    abstract fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)
}
