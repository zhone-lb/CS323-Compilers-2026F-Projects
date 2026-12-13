parser grammar Splc;
options { tokenVocab=SplLexer; }
program: globalDef* EOF;
globalDef: structDef | functionDef | globalVarDef;
structDef: STRUCT Identifier LBRACE fieldDef* RBRACE SEMI;
fieldDef: variableDecl SEMI;
globalVarDef: variableDecl SEMI;
functionDef: type Identifier LPAREN parameterList? RPAREN block;
parameterList: parameter (COMMA parameter)*;
parameter: variableDecl;
type: INT | STRUCT Identifier;
variableDecl: type Identifier arrayDimension*;
arrayDimension: LBRACK Number RBRACK;
block: LBRACE statement* RBRACE;
statement
 : block               #BlockStmt
 | localVarDef         #LocalVarStmt
 | ifStatement         #IfStmt
 | whileStatement      #WhileStmt
 | returnStatement     #ReturnStmt
 | expressionStatement #ExprStmt
 ;
localVarDef: variableDecl (ASSIGN expression)? SEMI;
ifStatement: IF LPAREN expression RPAREN block (ELSE block)?;
whileStatement: WHILE LPAREN expression RPAREN block;
returnStatement: RETURN expression SEMI;
expressionStatement: expression SEMI;
argumentList: expression (COMMA expression)*;
expression
 : Number                                    #NumberExpr
 | Identifier LPAREN argumentList? RPAREN    #CallExpr
 | Identifier                                #VarExpr
 | LPAREN expression RPAREN                  #ParenExpr
 | expression LBRACK expression RBRACK       #ArrayAccessExpr
 | expression DOT Identifier                 #MemberExpr
 | <assoc=right> expression POW expression   #PowExpr
 | (PLUS | MINUS | NOT) expression           #UnaryExpr
 | expression (MUL | DIV | MOD) expression   #MulDivModExpr
 | expression (PLUS | MINUS) expression      #AddSubExpr
 | expression (LT | LE | GT | GE) expression #RelExpr
 | expression (EQ | NEQ) expression          #EqExpr
 | expression AND expression                 #AndExpr
 | expression OR expression                  #OrExpr
 | <assoc=right> expression ASSIGN expression #AssignExpr
 ;
