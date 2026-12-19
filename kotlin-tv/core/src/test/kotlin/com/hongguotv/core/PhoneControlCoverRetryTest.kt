package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

/**
 * 手机控制台的封面读取走串行队列：电视端一次 READ 冲突（「封面读取中，请稍后重试」）
 * 或一次网络抖动，都会让某张卡片拿不到图。这里锁定「自动重试」这一层契约，
 * 防止有人把重试逻辑退回成「只显示一个手动按钮」。
 */
class PhoneControlCoverRetryTest {
    private val html = PhoneControlPage.html("test-nonce")

    private fun body(name: String): String {
        val start = html.indexOf("function $name(")
        assertTrue("$name 必须存在于页面脚本中", start >= 0)
        // 页面脚本是压平的单行写法，函数体以「下一个 function 声明」或「;function」为界。
        val next = html.indexOf("function ", start + name.length + 12)
        return if (next > start) html.substring(start, next) else html.substring(start)
    }

    @Test
    fun coverFailuresAreRetriedAutomaticallyInsteadOfShowingAManualButton() {
        val retry = body("coverRetry")
        val tries = retry.indexOf("job.tries=(job.tries||0)+1")
        val requeue = retry.indexOf("coverQueue.push(job)")
        val manual = retry.indexOf("重试封面")
        assertTrue("失败后必须先累加重试次数", tries >= 0)
        assertTrue("未达上限时应重新入队", requeue > tries)
        assertTrue("手动按钮只能出现在自动重试之后", manual > requeue)
        assertTrue("自动重试要退避等待，不能立刻空转重排", retry.contains("setTimeout"))
        assertTrue("自动重试上限必须存在", html.contains("coverMaxTries"))
    }

    @Test
    fun exhaustedRetriesStillOfferManualRecoveryThatResetsTheCounter() {
        val retry = body("coverRetry")
        assertTrue("手动重试要把计数清零，否则按钮永远失效", retry.contains("job.tries=0"))
        assertTrue("手动重试要重新入队", retry.contains("coverQueue.push(job)"))
    }

    @Test
    fun staleJobsFromAPreviousRenderAreDropped() {
        val retry = body("coverRetry")
        val next = body("nextCover")
        assertTrue("重试前要校验 epoch，避免把旧列表的封面写回新列表", retry.contains("job.epoch!==coverEpoch"))
        assertTrue("拉取封面失败必须回到重试流程", next.contains("coverRetry(job)"))
        assertTrue("列表重绘要作废旧封面任务", html.contains("coverEpoch++"))
    }

    @Test
    fun aCoverThatTrulyDoesNotExistIsNotRetriedForever() {
        val next = body("nextCover")
        assertTrue("没有封面时应直接提示，不进入重试", next.contains("暂无封面"))
        assertFalse(
            "「暂无封面」分支不能调用重试，否则会无限重试",
            next.substring(next.indexOf("暂无封面"), next.indexOf("暂无封面") + 40).contains("coverRetry"),
        )
    }
}