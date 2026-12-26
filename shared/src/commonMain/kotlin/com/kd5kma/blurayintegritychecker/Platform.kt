package com.kd5kma.blurayintegritychecker

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform
