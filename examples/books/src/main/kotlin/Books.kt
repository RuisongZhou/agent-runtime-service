package com.example.books

private val books = mapOf("B01" to "月球邮局", "B02" to "海底菜园")

fun titleOf(bookId: String): String? = books[bookId]
