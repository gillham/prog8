import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeStrictlyIncreasing
import io.kotest.matchers.shouldBe
import prog8.codegen.intermediate.RegisterPool
import prog8.intermediate.IRDataType
import prog8.intermediate.RegisterNum

class TestRegisterPool: FunSpec({

    test("the pool steps over the reserved syscall registers instead of running out at them") {
        val pool = RegisterPool()
        val numbers = List(100000) { pool.next(IRDataType.WORD) }
        numbers.shouldBeStrictlyIncreasing()
        numbers.none { RegisterNum.isReserved(it) } shouldBe true
        numbers.last() shouldBe 100000 + RegisterNum.RESERVED.count()
        pool.getTypes()[RegisterNum(RegisterNum.RESERVED.first)] shouldBe IRDataType.WORD
    }
})
