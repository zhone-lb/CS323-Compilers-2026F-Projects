# SPL 编译器与 IR Model

本目录实现 SPL 到 LLVM IR 的翻译。当前已经完成结构化 IR 表示层及代码生成器重构，为 Project 6 的各项优化 Pass 提供公共基础。基础生成行为已通过公开样例和额外回归样例验证，优化 Pass 可以在此基础上独立开发。

## 1. 目录结构与编译流程

| 路径 | 职责 |
| --- | --- |
| [IRGenerator.java](IRGenerator.java) | 访问 ANTLR 语法树、管理作用域和当前函数/基本块、构建 IR Module |
| [ExpressionGenerator.java](ExpressionGenerator.java) | 表达式、函数调用、地址计算、短路求值 |
| [StatementGenerator.java](StatementGenerator.java) | 声明、赋值表达式语句、if/while、return |
| [codegen/](codegen/) | 源语言表达式值 `Value`、左值地址 `Address` |
| [symbol/](symbol/) | SPL 符号表、词法作用域、变量和函数 |
| [type/](type/) | SPL 的 int、数组和结构体类型 |
| [ir/](ir/) | LLVM IR 的结构化表示、修改接口及文本序列化 |
| `optimization/` | 建议放置各优化 Pass 和按需实现的 Analysis |

```text
SPL 源程序
    ↓ ANTLR
Splc.ProgramContext
    ↓ IRGenerator.generateModel()
IRModule
    ↓ Optimization Passes（待接入，可依次原地修改 IRModule）
IRModule
    ↓ IRPrinter.print()
LLVM IR String
```

`IRGenerator.generate(ProgramContext)` 是固定框架调用的入口。目前已实现下面的流程。

```java
public String generate(Splc.ProgramContext tree) {
    IRModule ir = generateModel(tree);
    return IRPrinter.print(ir);
}
```

后续在生成 Model 与调用 Printer 之间调用各个 Pass 即可。也可以通过公开的 `generateModel(tree)` 获取独立 Module 进行测试。

## 2. IR Model 表示层

```mermaid
classDiagram
    IRModule "1" *-- "*" IRFunction
    IRModule "1" *-- "*" StructDefinition
    IRModule "1" *-- "*" GlobalVariable
    IRFunction "1" *-- "*" IRBasicBlock
    IRFunction --> IRValue : parameters
    IRBasicBlock "1" *-- "*" IRInstruction
    IRInstruction --> IRValue : result / operands
    IRValue --> IRType
    IRBasicBlock --> IRBasicBlock : CFG
```

| 类 | 表示内容 |
| --- | --- |
| [IRModule](ir/IRModule.java) | 按序保存模块级定义，分配新的 SSA 临时值和基本块标签 |
| [IRFunction](ir/IRFunction.java) | 函数名、返回类型、参数、基本块列表、外部声明标记 |
| [IRBasicBlock](ir/IRBasicBlock.java) | 基本块名、所属函数、有序指令列表及控制流边 |
| [IRInstruction](ir/IRInstruction.java) | Opcode、可选 SSA 结果、操作数列表、所属基本块；特殊指令保存额外信息 |
| [IRValue](ir/IRValue.java) | `Local`（SSA 值或参数）、`Constant`（字面量）、`Global`（全局变量地址） |
| [IRType](ir/IRType.java) | `I1`、`I32`、`I64`、`PTR`、数组和命名结构体类型 |
| [IRPrinter](ir/IRPrinter.java) | 统一输出模块定义、函数、基本块、指令、类型和操作数 |

### 2.1 构建与维护

Model 的所属关系通过对象及有序列表维护。控制流边、SSA 操作数、调用目标等通过对象引用表达，允许形成有环的控制流图及任意合法的值依赖关系。

生成器维护 `currentFunction` 和 `currentBlock` 两个当前指针。访问嵌套语句时沿用 ANTLR Visitor 的递归调用栈和现有的词法作用域。具体的 `emitInstr(IRInstruction)` 将指令追加到当前基本块，并由 `IRBasicBlock` 维护指令的所属关系及终结指令的位置。

- `newLlvmBlock(prefix)` 创建基本块对象，便于在目标块尚未生成时建立分支。
- `startLlvmBlock(block)` 将该块加入当前函数的基本块列表并切换当前指针。
- `emitAlloca(type)` 将存储分配插入函数入口块，保留原有参数存储和局部变量初始化的顺序。
- 块是否终结由最后一条指令是否为 `br` 或 `ret` 决定。

### 2.2 值、类型和指令

生成器的 `codegen.Value` 与 `codegen.Address` 保留 SPL 类型，用于语义相关的代码生成。其 `operand` 和 `pointer` 字段分别引用底层的 `IRValue`。变量符号中的存储位置同样保存 `IRValue`。

SSA 值（包括函数参数）使用 `IRValue.Local` 的对象身份进行引用，名称只用于输出。Pass 创建新临时值时应使用 `module.newTemp(type)`；创建新基本块使用 `module.newBlock(prefix)`，再通过 `function.addBlock(block)` 加入函数。新对象使用模块内的命名计数器。

`IRValue.Constant` 保存 IR 类型和字面量，例如 `IRValue.Constant.i32(42)`。字面量当前以字符串保存，整数常量折叠时应按目标位宽和有符号运算语义解析。IR 类型可以通过 `equals()` 比较，SPL 数组类型在函数参数位置被映射为 LLVM 的 `ptr`。

当前指令表示覆盖基础生成器实际使用的 LLVM 指令。

| 指令类别 | 构建方式 / 特有信息 |
| --- | --- |
| 算术（`ADD/SUB/MUL/SDIV/SREM`） | `IRInstruction.binary(opcode, result, left, right)` |
| 内存（`LOAD/STORE`） | `load(result, address)`、`store(value, address)` |
| `ALLOCA` | `new IRInstruction.Alloca(result, allocatedType)` |
| `GEP` | `new IRInstruction.Gep(result, sourceType, base, indices)` |
| `ICMP` | `new IRInstruction.Compare(result, predicate, left, right)` |
| `ZEXT` | `IRInstruction.zext(result, value)` |
| `CALL` | `new IRInstruction.Call(result, callee, arguments)`，直接引用目标 `IRFunction` |
| `PHI` | `new IRInstruction.Phi(result, incoming)`，输入值与前驱块一一配对 |
| `BR` | `new IRInstruction.Branch(target)` 或 `Branch(condition, trueTarget, falseTarget)` |
| `RET` | `IRInstruction.ret(value)` |

例如，`%t2 = add i32 %t0, %t1` 可通过 `IRInstruction.binary(Opcode.ADD, t2, t0, t1)` 构造，三个值都是 `IRValue` 对象。通用的 `opcode()`、`result()`、`operands()` 便于优化 Pass 扫描和匹配指令，`Compare.predicate()` 等接口提供额外信息。`store`、`br`、`ret` 的 `result()` 为 `null`。

## 3. Pass 开发说明

### 3.1 接入约定

建议在 `impl.optimization` 包中为各优化建立独立的 Java 类，并约定统一接口，例如：

```java
public interface OptimizationPass {
    boolean run(IRModule module);
}
```

建议返回值表示本轮是否修改了 Module，便于后续组织迭代优化。该接口与 Pass 流水线目前属于待接入设计；现有 Model 已提供直接操作所需的数据结构与 API。

函数遍历时应跳过外部声明（如 `read`、`write`、`__spl_pow`），它们没有基本块。

```java
for (IRFunction function : module.functions()) {
    if (function.isDeclaration()) continue;
    for (IRBasicBlock block : function.blocks()) {
        // 在 block 上进行局部优化，或结合整个 function 进行分析。
    }
}
```

### 3.2 常用查询和修改接口

| 所属类型 | 接口 | 用途 |
| --- | --- | --- |
| `IRModule` | `functions()`、`function(name)` | 获取函数或声明 |
| `IRModule` | `newTemp(type)`、`newBlock(prefix)` | 创建具有新名称的值与基本块 |
| `IRFunction` | `parameters()`、`entry()`、`blocks()` | 查询函数结构 |
| `IRFunction` | `definitionOf(value)` | 查找产生 SSA 值的指令 |
| `IRFunction` | `usersOf(value)` | 查询使用该值的指令 |
| `IRFunction` | `replaceUses(oldValue, newValue)` | 替换函数中所有对应的值引用 |
| `IRFunction` | `addBlock(block)`、`removeBlock(block)` | 增删基本块 |
| `IRBasicBlock` | `instructions()`、`terminator()`、`parent()` | 查询块的指令及所属函数 |
| `IRBasicBlock` | `successors()`、`predecessors()` | 查询当前 CFG |
| `IRBasicBlock` | `append(inst)`、`insert(index, inst)`、`remove(inst)` | 增删和移动指令 |
| `IRInstruction` | `result()`、`operands()`、`parent()`、`opcode()` | 匹配指令及查询值 |
| `IRInstruction` | `setOperand(index, value)`、`replaceOperand(old, new)` | 替换操作数，要求类型一致 |
| `IRInstruction` | `isTerminator()`、`hasSideEffects()`、`mayReadMemory()`、`mayWriteMemory()` | 初步判断控制流和内存副作用 |
| `IRInstruction.Branch` | `targets()`、`setTarget(index, block)` | 查询和调整跳转目标 |
| `IRInstruction.Phi` | `incoming()`、`addIncoming(value, block)`、`setIncomingBlock(index, block)`、`removeIncoming(index)` | 维护 Phi 的输入值与前驱关系 |

`definitionOf()` 在参数、常量和全局变量等没有本函数定义指令的值上返回 `null`。Def-Use 和 CFG 前驱目前通过扫描当前对象按需计算，可以直接反映修改后的 IR。分析规模扩大后，可按需为单个函数建立索引。

### 3.3 值替换与冗余指令删除示例

下面的片段演示实现局部代数化简时，如何将一个已经确认符合 `x + 0` 规则的指令结果替换为 `x`。

```java
// 已确认 inst 是可安全化简的 add 指令，右操作数为零。
IRValue replacement = inst.operands().get(0);
function.replaceUses(inst.result(), replacement);
inst.parent().remove(inst);
```

如果需要在遍历指令时修改基本块，可以先创建快照，如 `List.copyOf(block.instructions())`，避免迭代过程中修改列表。Model 的列表查询接口大多返回只读视图，应使用相应的增删和替换方法维护对象的所属关系。

### 3.4 修改控制流和内存操作

- 每个基本块必须以一个终结指令结束；指令插入位置应在终结指令之前，`phi` 应位于基本块开头。
- 条件 `Branch` 的操作数为 `i1`，两个目标依次为 true 和 false；无条件分支只包含一个目标。可以移除原终结指令，再追加新的分支。
- 调整分支目标或删除基本块时，需要同步修改受影响的 Phi 输入、移除对被删值或块的引用，并维护 SSA 支配关系。`removeBlock()` 只负责解除所属关系，相关 CFG 和 Phi 修改由 Pass 完成。
- 移动指令时，先调用原基本块的 `remove(inst)`，再在目标基本块调用 `insert(index, inst)`。该指令结果对象可以继续被原有使用者引用。
- `hasSideEffects()` 保守保留所有调用、写内存和终结指令。`mayReadMemory()` 识别 load 与 call，`mayWriteMemory()` 识别 store 与 call。内存优化时还需考虑地址别名；外提指令时还需确认移动后不会引入非法访问、除零等原本未执行的计算。
- 局部变量当前仍通过入口块 `alloca` 和后续 load/store 实现。Mem2Reg 应优先处理直接 load/store 的局部 `i32` 存储槽，并在控制流汇合处按需插入 Phi。

### 3.5 如何扩展 Model

Model 保存程序事实，例如操作数、指令类型、分支目标。支配树、支配边界、循环集合、活跃变量和别名结果等分析信息可以在独立 Analysis 类中按需计算。修改 CFG 或操作数后，重新构建受影响的分析索引。

如果某个 Pass 需要基础生成器之外的新指令，例如常量除法优化使用的移位、符号扩展或截断，可以逐步增加 `IRInstruction.Opcode`、相应的构造接口和 `IRPrinter.printInstruction()` 分支，并同步检查类型及副作用语义。当前 `I64` 类型已支持序列化，具体的新算术或转换指令仍需扩展。

## 4. 验证方式

从仓库根目录执行（将 ANTLR JAR 路径替换为本地实际路径）。

```bash
make test ANTLR_JAR=libs/antlr-4.13.2-complete.jar
```

也可以单独生成 IR 并验证。

```bash
make build ANTLR_JAR=libs/antlr-4.13.2-complete.jar
java -cp target/project.jar:libs/antlr-4.13.2-complete.jar \
    Main --emit-ir examples/sample.spl > /tmp/project6.ll
opt-19 -passes=verify -disable-output /tmp/project6.ll
```

建议每个 Pass 使用小型 SPL 或直接构造的 IR Model 验证独立功能，并在流水线集成后检查公开样例与自建边界样例的运行结果。IR 验证检查结构和类型合法性，程序输出对比用于验证语义。项目评分依据最终可执行程序的 CPU Time。

各成员的优化方向与实施优先级见 [Project 6 编译优化方案](../../../../project6-optimization-plan.md)。
