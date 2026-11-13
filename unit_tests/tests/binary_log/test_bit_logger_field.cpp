//
// Created by kifir on 1/6/25.
//

#include "pch.h"

#include <array>
#include <cstring>

#include "mlg_field.h"
#include "binary_mlg_logging.h"
#include "idle_state_generated.h"

namespace {
class BitLoggerFieldTest : public ::testing::Test {
        static constexpr uint8_t COIL_STATE_12_BIT_NUMBER = 11;
    protected:
        void SetUp() override;

        void checkBitLoggerField(bool expected, const char* context);
        void updateTestBit(bool value);

        std::unique_ptr<output_channels_s> m_testOutputChannels;
        std::unique_ptr<MLG::Entries::Field> m_logField;
        std::array<char, 6> m_buffer;
    };

    void BitLoggerFieldTest::SetUp() {
        m_testOutputChannels = std::make_unique<output_channels_s>();

        const uint32_t testCoilStateBlockOffset = (
			reinterpret_cast<const char*>(&m_testOutputChannels->outputRequestPeriod)
				- reinterpret_cast<const char*>(m_testOutputChannels.get())
        ) - sizeof(uint32_t);
        m_logField = std::make_unique<MLG::Entries::Field>(
            *m_testOutputChannels,
            testCoilStateBlockOffset,
            COIL_STATE_12_BIT_NUMBER,
            "coilState12",
            ""
        );

        m_buffer.fill(0xAA);
        ASSERT_THAT(m_buffer, ::testing::ElementsAre(0xAA, 0xAA, 0xAA, 0xAA, 0xAA, 0xAA));
    }

    void BitLoggerFieldTest::checkBitLoggerField(const bool expected, const char* const context) {
        EXPECT_EQ(1u, m_logField->writeData(m_buffer.data(), nullptr)) << context;
        EXPECT_THAT(m_buffer, ::testing::ElementsAre((expected ? 0x01 : 0x00), 0xAA, 0xAA, 0xAA, 0xAA, 0xAA));
    }

    void BitLoggerFieldTest::updateTestBit(const bool value) {
        m_testOutputChannels->coilState12 = value;
    }

    // If the following test fails, at first please check that in `output_channels_generated.h` header:
    //  1. bits block with `coilState12` bit precedes `outputRequestPeriod` field
    //  2. `coilState12` bit number equals `BitLoggerFieldTest::COIL_STATE_12_BIT_NUMBER` constant
    TEST_F(BitLoggerFieldTest, checkBitSwitching) {
        checkBitLoggerField(false, "default");

        updateTestBit(true);
        checkBitLoggerField(true, "bit is on");

        updateTestBit(false);
        checkBitLoggerField(false, "bit is off");
    }

    // Where a bit of a live data struct lives, the way log_fields_generated.h describes one: the offset of its
    // 32-bit block from the first byte of the struct, and the number of the bit inside that block.
    struct BitPlace {
        uint32_t blockOffset;
        uint8_t bitNumber;
    };

    template <typename TStruct, typename TSetBit>
    BitPlace locateBit(TSetBit setBit) {
        TStruct probe;
        // through void*: the struct has member initializers, and -Werror=class-memaccess guards plain memset
        std::memset(static_cast<void*>(&probe), 0, sizeof(probe));
        setBit(probe);
        const unsigned char* const bytes = reinterpret_cast<const unsigned char*>(&probe);
        for (size_t i = 0; i < sizeof(probe); i++) {
            unsigned char changed = bytes[i];
            if (changed != 0) {
                uint8_t bitInByte = 0;
                while ((changed & 1) == 0) {
                    changed >>= 1;
                    bitInByte++;
                }
                const size_t blockOffset = i - i % sizeof(uint32_t);
                return { static_cast<uint32_t>(blockOffset), static_cast<uint8_t>((i - blockOffset) * 8 + bitInByte) };
            }
        }
        ADD_FAILURE() << "the bit was not found in the struct";
        return { 0, 0 };
    }

    struct TestInterface {
        virtual ~TestInterface() = default;
        virtual int first() { return 1; }
    };

    struct TestModuleBase {
        virtual ~TestModuleBase() = default;
        virtual int second() { return 2; }
    };

    // The shape of IdleController: an interface, EngineModule, and only then the live data struct. The struct
    // sits behind two vtable pointers, so the address of the owner is not the address of the struct.
    struct TestIdleOwner : public TestInterface, public TestModuleBase, public idle_state_s {
    };

    // The guard in mlg_field.h is static_assert(std::is_standard_layout_v<TValue>). These lines prove on the host
    // that it refuses every real owner that keeps its struct behind a vtable pointer - also the ones whose log
    // fields exist in firmware builds only (IdleController) - and that it accepts the structs themselves. So a
    // field list that hands over an owner instead of its struct cannot compile.
    static_assert(!std::is_standard_layout_v<TestIdleOwner>);
    static_assert(!std::is_standard_layout_v<IdleController>);
    static_assert(!std::is_standard_layout_v<FanControl1>);
    static_assert(!std::is_standard_layout_v<KnockController>);
    static_assert(!std::is_standard_layout_v<PrimeController>);
    static_assert(!std::is_standard_layout_v<FuelComputer>);
    static_assert(!std::is_standard_layout_v<LambdaMonitor>);
#if EFI_BOOST_CONTROL
    static_assert(!std::is_standard_layout_v<BoostController>);
#endif
    static_assert(std::is_standard_layout_v<idle_state_s>);
    static_assert(std::is_standard_layout_v<fan_control_s>);
    static_assert(std::is_standard_layout_v<knock_controller_s>);
    static_assert(std::is_standard_layout_v<prime_injection_s>);
    static_assert(std::is_standard_layout_v<fuel_computer_s>);
    static_assert(std::is_standard_layout_v<lambda_monitor_s>);
    static_assert(std::is_standard_layout_v<output_channels_s>);
    static_assert(std::is_standard_layout_v<engine_state_s>);

    // SD card logs had every idle bit wrong: the bit log field was given the IdleController itself, while the
    // offset of the bits is counted from the first byte of idle_state_s. On the ECU that read the bits out of
    // 'idle: base value', 8 bytes early. The generated field list now hands over the struct (static_cast), and
    // mlg_field.h refuses an owner which is not a plain struct at compile time.
    TEST(BitLoggerField, bitOfStructBehindVtablePointers) {
        TestIdleOwner owner;
        const idle_state_s& state = owner;
        ASSERT_NE(static_cast<const void*>(&owner), static_cast<const void*>(&state))
            << "the premise of this test: the struct does not start where its owner starts";

        const BitPlace cranking = locateBit<idle_state_s>([](idle_state_s& s) { s.isCranking = true; });
        const BitPlace coasting = locateBit<idle_state_s>([](idle_state_s& s) { s.isIdleCoasting = true; });
        ASSERT_EQ(cranking.blockOffset, coasting.blockOffset);
        ASSERT_NE(cranking.bitNumber / 8, coasting.bitNumber / 8) << "two different bytes of the bits block are wanted";

        // exactly what log_fields_generated.h does for a bit
        const MLG::Entries::Field crankingField{
            static_cast<const idle_state_s&>(owner), cranking.blockOffset, cranking.bitNumber, "Idle: cranking", ""
        };
        const MLG::Entries::Field coastingField{
            static_cast<const idle_state_s&>(owner), coasting.blockOffset, coasting.bitNumber, "Idle: coasting", ""
        };
        EXPECT_EQ(static_cast<const void*>(&state), crankingField.getAddr());
        EXPECT_TRUE(crankingField.isBitField());

        for (const bool value : { false, true, false }) {
            owner.isCranking = value;
            owner.isIdleCoasting = !value;

            char logged = 0x55;
            EXPECT_EQ(1u, crankingField.writeData(&logged, nullptr));
            EXPECT_EQ(value ? 1 : 0, logged) << "Idle: cranking while the bit is " << value;
            EXPECT_EQ(value ? 1.0 : 0.0, crankingField.readValueAsDouble(nullptr));

            logged = 0x55;
            EXPECT_EQ(1u, coastingField.writeData(&logged, nullptr));
            EXPECT_EQ(value ? 0 : 1, logged) << "Idle: coasting while the bit is " << !value;
            EXPECT_EQ(value ? 0.0 : 1.0, coastingField.readValueAsDouble(nullptr));
        }
    }

    const MLG::Entries::Field* findLogField(const char* const name) {
        const MLG::Entries::Field* found = nullptr;
        MLG::forEachField([&](const MLG::Entries::Field& field) {
            if (found == nullptr && std::strcmp(field.getName(), name) == 0) {
                found = &field;
            }
        });
        return found;
    }

    // one bit as the SD card logger writes it into a record; -1 when there is no such log field
    int readLoggedBit(const char* const name) {
        const MLG::Entries::Field* const field = findLogField(name);
        if (field == nullptr) {
            ADD_FAILURE() << "no log field is named " << name;
            return -1;
        }
        EXPECT_TRUE(field->isBitField()) << name;
        char logged = 0x55;
        EXPECT_EQ(1u, field->writeData(&logged, MLG::getUnitTestFieldOffset(*field))) << name;
        return logged;
    }

    struct LoggedBitCase {
        const char* logFieldName;
        void (*setBit)(bool value);
    };

    // The real field list (log_fields_generated.h) against real engine modules. Each of these owners keeps its
    // live data struct behind at least one vtable pointer, and each of these bits was read from the wrong place
    // by the SD card logger: bits whose block starts the struct came out of the vtable pointer itself (constant
    // for a firmware build - 'lambdaCurrentlyGood' was 0 in every SD log), the others out of a neighbouring field.
    TEST(BinaryLogBitFields, bitsOfEngineModulesAreReadFromTheirOwnStruct) {
        EngineTestHelper eth(engine_type_e::TEST_ENGINE);

        const LoggedBitCase cases[] = {
            // struct LambdaMonitorBase : lambda_monitor_s, with virtual functions of its own
            { "lambdaCurrentlyGood", [](bool value) { engine->lambdaMonitor.lambdaCurrentlyGood = value; } },
            { "lambdaMonitorCut", [](bool value) { engine->lambdaMonitor.lambdaMonitorCut = value; } },
            // struct IFuelComputer : fuel_computer_s, with virtual functions of its own
            { "injectorHwIssue", [](bool value) { engine->fuelComputer.injectorHwIssue = value; } },
            // engine modules: EngineModule first, then the struct
            { "fan1cranking", [](bool value) { engine->module<FanControl1>().unmock().cranking = value; } },
            { "fan1Broken CLT", [](bool value) { engine->module<FanControl1>().unmock().brokenClt = value; } },
            { "fan2cranking", [](bool value) { engine->module<FanControl2>().unmock().cranking = value; } },
            { "Knock: Detected recently", [](bool value) { engine->module<KnockController>().unmock().hasKnockRecently = value; } },
            { "IsFuelPriming", [](bool value) { engine->module<PrimeController>().unmock().m_isPriming = value; } },
#if EFI_BOOST_CONTROL
            { "isTpsInvalid", [](bool value) { engine->module<BoostController>().unmock().isTpsInvalid = value; } },
#endif
            // not behind a vtable pointer: these were right before as well and must stay so
            { "dfcoActive", [](bool value) { engine->outputChannels.dfcoActive = value; } },
            { "Ign: Lua Spark Skip", [](bool value) { engine->ignitionState.luaIgnitionSkip = value; } },
        };

        for (const LoggedBitCase& bitCase : cases) {
            for (const bool value : { true, false, true }) {
                bitCase.setBit(value);
                EXPECT_EQ(value ? 1 : 0, readLoggedBit(bitCase.logFieldName))
                    << bitCase.logFieldName << " after the bit was set to " << value;
            }
            bitCase.setBit(false);
        }
    }
}
