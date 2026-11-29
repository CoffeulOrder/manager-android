package com.ormo.manager.network

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime

/** 서버의 날짜 · 시각 문자열(ISO 8601)을 그대로 읽고 쓴다. */
fun apiGson(): Gson = GsonBuilder()
    .registerTypeAdapter(OffsetDateTime::class.java, textAdapter(OffsetDateTime::parse))
    .registerTypeAdapter(LocalDate::class.java, textAdapter(LocalDate::parse))
    .registerTypeAdapter(LocalTime::class.java, textAdapter(LocalTime::parse))
    .create()

private fun <T : Any> textAdapter(parse: (CharSequence) -> T): TypeAdapter<T> = object : TypeAdapter<T>() {
    override fun write(out: JsonWriter, value: T) {
        out.value(value.toString())
    }

    override fun read(reader: JsonReader): T = parse(reader.nextString())
}.nullSafe()
